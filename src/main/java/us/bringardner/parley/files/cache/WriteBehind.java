/**
 * <PRE>
 *
 * Copyright Tony Bringardner 2026 <A href="http://bringardner.com/tony">Tony Bringardner</A>
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       <A href="http://www.apache.org/licenses/LICENSE-2.0">http://www.apache.org/licenses/LICENSE-2.0</A>
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 *  </PRE>
 *
 *	@author Tony Bringardner
 */
package us.bringardner.parley.files.cache;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceReplace;
import us.bringardner.parley.files.Syncable;
import us.bringardner.parley.files.tree.VirtualFileSourceFactory;

/**
 * The files that have been written in memory and not yet to the backing file system, in the order they were
 * written, and the thread that sends them.
 * <p>
 * Only the content of a file is queued. A file is queued as a whole: when it is written again before it is sent, the
 * latest content replaces the earlier one and is sent once, where the file first stood in the line. Every other change
 * (create, delete, rename, make a folder) first sends everything that is queued, so the backing file system sees
 * everything in the order it was done.
 * </p>
 */
final class WriteBehind {

	/** the content of a file that is waiting to be sent */
	static final class Dirty {
		final byte [] data;
		final long modified;

		Dirty(byte [] data, long modified) {
			this.data = data;
			this.modified = modified;
		}
	}

	private final CachingFileSourceFactory owner;
	private static final long MAX_RETRY_NANOS = TimeUnit.SECONDS.toNanos(60);
	private final long flushIntervalNanos;
	private final long maxDirtyBytes;
	private final int retryLimit;

	/** guards what follows, up to the flush counters */
	private final ReentrantLock lock = new ReentrantLock();
	/** the flusher waits here for work, for the end of its interval, and for the factory to close */
	private final Condition wake = lock.newCondition();
	/** a writer that finds the queue full waits here for room */
	private final Condition space = lock.newCondition();
	private final Map<String, Dirty> dirty = new HashMap<>();
	private final ArrayDeque<String> queue = new ArrayDeque<>();
	private final Set<String> queued = new HashSet<>();
	private long dirtyBytes;
	private boolean closed;
	/** a writer is waiting for room, so the flusher should not wait out its interval */
	private boolean pressure;
	private Thread thread;

	/** one flush at a time; guards unsynced */
	private final ReentrantLock flushLock = new ReentrantLock();
	private final AtomicLong roundsStarted = new AtomicLong();
	private final AtomicLong durableRoundsStarted = new AtomicLong();
	private volatile IOException lastRoundError;
	/** how many rounds failed in a row; the cache stops for good when it passes retryLimit */
	private volatile int failures;
	/** set once, when the cache stops for good; then every write, flush and close throws it */
	private volatile IOException stoppedBy;
	/** files sent to the backing file system without being synced, since the last sync */
	private final Set<String> unsynced = new LinkedHashSet<>();
	/** hidden files that a send started and did not finish; guarded by flushLock */
	private final Set<FileSource> strays = new LinkedHashSet<>();
	/** queued files that were seen not to exist in the backing file system; a set that is not limited, as the files that wait are */
	private final Set<String> fresh = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final String TEMP_SUFFIX = ".cache-new";

	WriteBehind(CachingFileSourceFactory owner, long flushIntervalMillis, long maxDirtyBytes, int retryLimit) {
		this.owner = owner;
		this.retryLimit = retryLimit;
		this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(flushIntervalMillis);
		this.maxDirtyBytes = maxDirtyBytes;
	}

	// ---- what is waiting

	/**
	 * How long to wait before the next try: the interval; after failed rounds in a row it doubles each time, up to a
	 * minute (never less than the interval).
	 */
	static long retryDelayNanos(long intervalNanos, int failed) {
		long delay = intervalNanos;
		for(int idx = 1; idx < failed && delay < MAX_RETRY_NANOS; idx++) {
			delay *= 2;
		}
		return failed == 0 ? intervalNanos : Math.max(intervalNanos, Math.min(delay, MAX_RETRY_NANOS));
	}

	boolean isStopped() {
		return stoppedBy != null;
	}

	private void checkStopped() throws IOException {
		IOException e = stoppedBy;
		if( e != null ) {
			throw new IOException("The caching file system stopped after "+failures+" failed attempts to write to the backing file system: "+e.getMessage(), e);
		}
	}

	/** @return what is waiting to be sent for this file, or null if there is nothing */
	Dirty get(String path) {
		lock.lock();
		try {
			return dirty.get(path);
		} finally {
			lock.unlock();
		}
	}

	boolean hasDirty() {
		lock.lock();
		try {
			return !dirty.isEmpty();
		} finally {
			lock.unlock();
		}
	}

	/** @return the names of the files in this folder that are waiting to be sent */
	List<String> dirtyNamesIn(String folder) {
		List<String> ret = new ArrayList<>();
		lock.lock();
		try {
			for(String path : dirty.keySet()) {
				if( folder.equals(VirtualFileSourceFactory.parentPath(path)) ) {
					ret.add(path.substring(path.lastIndexOf('/')+1));
				}
			}
		} finally {
			lock.unlock();
		}
		return ret;
	}

	/** @return how many bytes are waiting to be sent */
	long dirtyBytes() {
		lock.lock();
		try {
			return dirtyBytes;
		} finally {
			lock.unlock();
		}
	}

	/** @return how many files are waiting to be sent */
	int dirtyFiles() {
		lock.lock();
		try {
			return dirty.size();
		} finally {
			lock.unlock();
		}
	}

	// ---- queueing

	/**
	 * Takes the content of a file as the one to send. It waits while there is no room for it (the bytes waiting would
	 * pass maxDirtyBytes), unless nothing else is waiting.
	 *
	 * @throws IOException if closed, or interrupted while waiting
	 */
	void put(String path, byte [] data) throws IOException {
		lock.lock();
		try {
			while( true ) {
				if( closed ) {
					throw new IOException("The caching file system is closed: "+path);
				}
				checkStopped();
				Dirty old = dirty.get(path);
				long others = dirtyBytes-(old == null ? 0 : old.data.length);
				if( others <= 0 || others+data.length <= maxDirtyBytes ) {
					break;
				}
				pressure = true;
				wake.signalAll();
				try {
					space.await();
					checkStopped();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new InterruptedIOException("Interrupted while waiting for room to write "+path);
				}
			}
			Dirty old = dirty.put(path, new Dirty(data, System.currentTimeMillis()));
			dirtyBytes += data.length-(old == null ? 0 : old.data.length);
			if( queued.add(path) ) {
				queue.addLast(path);
			}
			if( thread == null ) {
				thread = new Thread(this::run, "caching-file-source-flush");
				thread.setDaemon(true);
				thread.start();
			}
			wake.signalAll();
		} finally {
			lock.unlock();
		}
	}

	// ---- sending

	private void run() {
		while( true ) {
			lock.lock();
			try {
				while( queue.isEmpty() && !closed && stoppedBy == null ) {
					wake.awaitUninterruptibly();
				}
				if( closed || stoppedBy != null ) {
					return;
				}
				int failed = failures;
				// (after a failure the wait grows: the interval, then twice that, and so on up to a minute; a writer waiting for room does not shorten it)
				long nanos = retryDelayNanos(flushIntervalNanos, failed);
				while( nanos > 0 && !closed && (failed > 0 || !pressure) ) {
					nanos = wake.awaitNanos(nanos);
				}
				pressure = false;
				if( closed ) {
					return;
				}
			} catch (InterruptedException e) {
				return;
			} finally {
				lock.unlock();
			}
			try {
				flush(false);
			} catch (IOException | RuntimeException e) {
				if( stoppedBy != null ) {
					owner.logError("Writing queued files to the backing file system failed "+failures+" times in a row; the caching file system has stopped, and what waits stays in memory", e);
					return;
				}
				owner.logWarn("Writing queued files to the backing file system failed (attempt "+failures+"); it will be tried again", e);
			}
		}
	}

	/** sends everything that is queued if there is anything */
	void flushIfDirty() throws IOException {
		if( hasDirty() ) {
			flush(false);
		}
	}

	/**
	 * Sends what was queued before this call to the backing file system, in order. A call that arrives while another is
	 * sending waits for it and then sends what that one did not cover; calls that arrive while one is waiting share the
	 * next one.
	 *
	 * @param durable also make what was sent durable (what {@link Syncable#sync()} does), including what earlier
	 *        flushes sent without
	 * @throws IOException if a file can't be written; what was not sent stays queued
	 */
	void flush(boolean durable) throws IOException {
		checkStopped();
		AtomicLong counter = durable ? durableRoundsStarted : roundsStarted;
		long ticket = counter.get();
		flushLock.lock();
		try {
			checkStopped();
			if( counter.get() > ticket ) {
				// (a round began after this call, so it covers it)
				IOException e = lastRoundError;
				if( e != null ) {
					throw new IOException(e.getMessage(), e);
				}
				return;
			}
			round(durable);
		} finally {
			flushLock.unlock();
		}
	}

	/** (flushLock is held) */
	private void round(boolean durable) throws IOException {
		roundsStarted.incrementAndGet();
		if( durable ) {
			durableRoundsStarted.incrementAndGet();
		}
		try {
			int count;
			lock.lock();
			try {
				count = queue.size();
			} finally {
				lock.unlock();
			}
			for(int idx = 0; idx < count; idx++) {
				sendNext(durable);
			}
			if( durable ) {
				syncEarlier();
			}
			deleteStrays();
			lastRoundError = null;
			failures = 0;
		} catch (IOException | RuntimeException e) {
			IOException failure = e instanceof IOException ? (IOException) e : new IOException(e.getMessage(), e);
			lastRoundError = failure;
			if( ++failures > retryLimit ) {
				lock.lock();
				try {
					stoppedBy = failure;
					wake.signalAll();
					space.signalAll();
				} finally {
					lock.unlock();
				}
			}
			throw e;
		}
	}

	private void sendNext(boolean durable) throws IOException {
		String path;
		Dirty sending;
		lock.lock();
		try {
			path = queue.pollFirst();
			if( path == null ) {
				return;
			}
			queued.remove(path);
			sending = dirty.get(path);
		} finally {
			lock.unlock();
		}
		if( sending == null ) {
			return;
		}
		try {
			FileSource real = owner.realFor(path);
			write(path, real, sending.data, durable);
		} catch (IOException | RuntimeException e) {
			lock.lock();
			try {
				if( queued.add(path) ) {
					queue.addFirst(path);
				}
			} finally {
				lock.unlock();
			}
			throw e;
		}
		fresh.remove(path);
		boolean sentLatest;
		lock.lock();
		try {
			sentLatest = dirty.get(path) == sending;
		} finally {
			lock.unlock();
		}
		if( durable ) {
			unsynced.remove(path);
		} else {
			unsynced.add(path);
		}
		// (what is kept for the folder is dropped before the file stops waiting, so a reader that no longer finds it
		// waiting finds it in the backing file system's listing)
		owner.sent(path, sending.data, sentLatest);
		lock.lock();
		try {
			if( dirty.get(path) == sending ) {
				dirty.remove(path);
				dirtyBytes -= sending.data.length;
				space.signalAll();
			}
		} finally {
			lock.unlock();
		}
	}

	/** a file that is queued was seen not to exist in the backing file system, so it is written in place */
	void markNew(String path) {
		fresh.add(path);
	}

	/** the name of the hidden file a replace is written to before it is renamed over the file (see {@link #hidden}) */
	static String tempNameOf(String name) {
		return "."+name+TEMP_SUFFIX;
	}

	/** true for a name the cache uses for a hidden file; such names are left out of listings */
	static boolean hidden(String name) {
		return name.length() > TEMP_SUFFIX.length()+1 && name.charAt(0) == '.' && name.endsWith(TEMP_SUFFIX);
	}

	/**
	 * (flushLock is held) Writes the content of a file. Where the backing file system replaces a file in one step, it is
	 * written to a hidden file next to it and renamed over it, so a failure or a crash in the middle leaves the old
	 * content and not half of the new. The hidden file has a fixed name, so one left behind by a failure is written
	 * again by the next send, and is deleted when everything has been sent.
	 */
	private void write(String path, FileSource real, byte [] data, boolean durable) throws IOException {
		// (a file that was read or sent before is known to exist, which saves asking)
		boolean oneStep = owner.canReplaceInOneStep() && real.getParentFile() != null
				&& !fresh.contains(path) && (owner.knownToExist(path) || (!owner.knownAbsent(path) && real.exists()));
		if( !oneStep ) {
			try (OutputStream out = real.getOutputStream(false)) {
				out.write(data);
				if( durable && out instanceof Syncable ) {
					((Syncable) out).sync();
				}
			}
			return;
		}
		FileSource temp = real.getParentFile().getChild(tempNameOf(real.getName()));
		strays.add(temp);
		try (OutputStream out = temp.getOutputStream(false)) {
			out.write(data);
			if( durable && out instanceof Syncable ) {
				((Syncable) out).sync();
			}
		}
		FileSourceReplace.copyAccess(real, temp);
		if( !temp.renameTo(real, true) ) {
			throw new IOException("could not replace "+real.getName());
		}
		strays.remove(temp);
	}

	/** (flushLock is held) deletes hidden files that failed sends left; one that can't be deleted now is tried again later */
	private void deleteStrays() {
		for(FileSource temp : new ArrayList<>(strays)) {
			try {
				if( !temp.exists() || temp.delete() ) {
					strays.remove(temp);
				}
			} catch (IOException | RuntimeException e) {
				// (tried again after the next send)
			}
		}
	}

	/** (flushLock is held) makes durable what earlier rounds sent without */
	private void syncEarlier() throws IOException {
		for(String path : new ArrayList<>(unsynced)) {
			FileSource real = owner.realFor(path);
			if( owner.knownToExist(path) || real.exists() ) {
				try (OutputStream out = real.getOutputStream(true)) {
					if( out instanceof Syncable ) {
						((Syncable) out).sync();
					}
				}
			}
			unsynced.remove(path);
		}
	}

	/** sends everything and stops sending; writes after this throw */
	void close() throws IOException {
		IOException failure = null;
		try {
			flush(true);
		} catch (IOException e) {
			failure = e;
		}
		Thread t;
		lock.lock();
		try {
			closed = true;
			wake.signalAll();
			space.signalAll();
			t = thread;
		} finally {
			lock.unlock();
		}
		if( t != null && t != Thread.currentThread() ) {
			try {
				t.join(10_000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		if( failure != null ) {
			throw failure;
		}
	}
}
