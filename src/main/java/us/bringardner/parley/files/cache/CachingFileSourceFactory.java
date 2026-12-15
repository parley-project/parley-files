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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import us.bringardner.parley.core.cache.ExpiringCache;
import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceTree;
import us.bringardner.parley.files.Syncable;
import us.bringardner.parley.files.tree.VirtualFileSourceFactory;

/**
 * A file system that keeps what it has read from another file system (the backing file system) in memory, so
 * the next read of the same file, or the next listing of the same folder, does not go back to it.
 * <p>
 * The backing folder is the top (/) of this file system, as it is for
 * {@link us.bringardner.parley.files.tree.ConfinedFileSourceFactory}.
 * </p>
 * <p>
 * <b>Writing.</b> In {@link WriteMode#THROUGH} everything that changes a file goes through to the backing file system
 * before the call returns, and drops what was kept for it, so the next read sees what was written. In
 * {@link WriteMode#BEHIND} (the default) the content of a file that was written is kept in memory when its stream is
 * closed and sent to the backing file system later, by a thread that sends what is waiting every
 * {@link #getFlushIntervalMillis()}; a file written again before it is sent is sent once, with its latest content.
 * Reads, listings, length and last-modified time see the waiting content at once. Every other change (create, delete,
 * rename, make a folder), a random-access stream opened for writing, and any call about a file that is waiting that this
 * file system does not answer itself (permissions, owner, times other than the last-modified time), first sends
 * everything that is waiting, so the backing file system sees the changes in the order they were made. Calling
 * {@link Syncable#sync()} on an output stream sends everything that is waiting, and syncs it. {@link #disConnect()}
 * sends everything, and ends the thread. When the process stops without it, what is waiting is lost.
 * </p>
 * <ul>
 * <li><b>What is kept.</b> The whole content of a file no larger than {@link #getMaxFileBytes()}, and the names in a
 * folder. A larger file is read from the backing file system each time and never kept. Everything else (whether a file
 * exists, its length, times, permissions, owner, links, locks, watching) is answered by the backing file system.</li>
 * <li><b>How much is kept.</b> At most {@link #getMaxCachedFiles()} files and as many folders, in parley-core's
 * {@link ExpiringCache}: when it is full the one used least recently is unloaded. An unloaded file is read again from the
 * backing file system the next time it is asked for. Nothing expires by time.</li>
 * <li><b>One writer.</b> This file system assumes it is the only one changing the backing folder while it is open, and
 * that a file is reached by one path. A file changed behind its back, or by way of a link or a second path to it, is not
 * noticed.</li>
 * </ul>
 * <p>
 * Streams opened for reading are served from the copy in memory; a stream that is open when the file is changed keeps
 * the content it was opened with.
 * </p>
 *
 * @since 2.0.1
 */
public class CachingFileSourceFactory extends FileSourceFactory {

	private static final long serialVersionUID = 1L;

	public static final String FACTORY_ID = "cache";

	/** how many files (and folders) are kept in memory */
	public static final String PROPERTY_MAX_CACHED_FILES = "maxCachedFiles";
	public static final int DEFAULT_MAX_CACHED_FILES = 1000;

	/** the largest file that is kept in memory, in bytes */
	public static final String PROPERTY_MAX_FILE_BYTES = "maxFileBytes";
	public static final long DEFAULT_MAX_FILE_BYTES = 4L*1024*1024;

	/** what the file system is called in a title */
	public static final String PROPERTY_LABEL = "label";

	/** whether a change is sent to the backing file system before the call returns, or later */
	public enum WriteMode {
		THROUGH, BEHIND
	}

	/** {@link WriteMode#THROUGH} or {@link WriteMode#BEHIND} */
	public static final String PROPERTY_WRITE_MODE = "writeMode";
	public static final WriteMode DEFAULT_WRITE_MODE = WriteMode.BEHIND;

	/** how often, in milliseconds, what is waiting is sent to the backing file system in write-behind mode */
	public static final String PROPERTY_FLUSH_INTERVAL = "flushInterval";
	public static final long DEFAULT_FLUSH_INTERVAL_MILLIS = 1000;

	/** how many bytes may wait to be sent in write-behind mode; a writer waits when they would pass it */
	public static final String PROPERTY_MAX_DIRTY_BYTES = "maxDirtyBytes";
	public static final long DEFAULT_MAX_DIRTY_BYTES = 64L*1024*1024;

	/** how many sends that fail in a row are tried again before the cache stops for good */
	public static final String PROPERTY_FLUSH_RETRY_LIMIT = "flushRetryLimit";
	public static final int DEFAULT_FLUSH_RETRY_LIMIT = 10;

	/** whether a file kept in memory is checked against the backing file system for a change made by someone else */
	public static final String PROPERTY_REVALIDATE = "revalidate";
	public static final boolean DEFAULT_REVALIDATE = false;

	/** the longest, in milliseconds, a file kept in memory is trusted without a check, when revalidate is on */
	public static final String PROPERTY_REVALIDATE_INTERVAL = "revalidateInterval";
	public static final long DEFAULT_REVALIDATE_INTERVAL_MILLIS = 5000;

	/** the most a single array can hold, with room for the JVM's own header */
	private static final long LARGEST_FILE_BYTES = Integer.MAX_VALUE-16;

	/** the answer for a file that is too large to keep: it is read from the backing file system each time */
	private static final byte [] TOO_LARGE = new byte[0];

	private final FileSource backing;
	private final String backingCanonical;
	private final int maxCachedFiles;
	private final long maxFileBytes;
	private final String label;
	private final WriteMode writeMode;
	private final long flushIntervalMillis;
	private final long maxDirtyBytes;
	private final int flushRetryLimit;
	private final boolean revalidate;
	private final long revalidateIntervalMillis;
	private final long revalidateNanos;
	/** null in write-through mode */
	private final transient WriteBehind behind;
	private final FileSourceTree view = new View();
	private final FileSource root;
	private volatile FileSource current;

	private final transient ExpiringCache<String, Loaded> content;
	private final transient ExpiringCache<String, String[]> listings;
	/** folders of the backing file system that were seen to be folders (the value is not used); dropped when anything changes there */
	private final transient ExpiringCache<String, Boolean> folders;
	/** the largest folder whose names are loaded to find out whether a new file is in it */
	static final int MAX_NAMES_FOR_NEW_FILES = 5000;
	/** folders that had more names than that, so they are not listed again for this (the value is not used) */
	private final transient ExpiringCache<String, Boolean> bigFolders;
	/** files that were seen not to exist in the backing file system, until something changes them (the value is not used) */
	private final transient ExpiringCache<String, Boolean> absent;
	/** what the backing file system said about being able to replace a file in one step */
	private final transient boolean atomicReplace;
	/** counts every change made through this file system, so a read that was in flight during a change keeps nothing */
	private final AtomicLong changes = new AtomicLong();
	/** counts the changes that make kept folder names wrong (not the files that are sent, which are followed by {@link #sentLog}) */
	private final AtomicLong structure = new AtomicLong();
	/** the files that were sent lately, so that names loaded while files were sent can be completed */
	private final transient SentLog sentLog = new SentLog();

	/**
	 * @param backing the folder that is kept; it is the top of this file system
	 * @param maxCachedFiles how many files, and how many folders, are kept in memory; 1 or more
	 * @param maxFileBytes the largest file that is kept in memory; 1 or more
	 * @param label what the file system is called in a title; null for none
	 * @param writeMode whether a change is sent before the call returns, or later
	 * @param flushIntervalMillis how often what is waiting is sent, in write-behind mode; 1 or more
	 * @param maxDirtyBytes how many bytes may wait to be sent, in write-behind mode; 1 or more
	 * @param flushRetryLimit how many sends that fail in a row are tried again before the cache stops for good; 0 or more
	 * @param revalidate whether a file kept in memory is checked for a change made by someone else
	 * @param revalidateIntervalMillis the longest a file is trusted without a check, when revalidate is on; 1 or more
	 * @throws IOException if backing is not a folder
	 */
	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes, String label,
			WriteMode writeMode, long flushIntervalMillis, long maxDirtyBytes,
			int flushRetryLimit, boolean revalidate, long revalidateIntervalMillis) throws IOException {
		if( backing == null || !backing.isDirectory() ) {
			throw new IOException("A caching file system needs a folder to keep: "+backing);
		}
		if( maxCachedFiles < 1 ) {
			throw new IllegalArgumentException(PROPERTY_MAX_CACHED_FILES+" must be at least 1: "+maxCachedFiles);
		}
		if( maxFileBytes < 1 || maxFileBytes > LARGEST_FILE_BYTES ) {
			throw new IllegalArgumentException(PROPERTY_MAX_FILE_BYTES+" must be from 1 to "+LARGEST_FILE_BYTES+": "+maxFileBytes);
		}
		if( writeMode == null ) {
			throw new IllegalArgumentException(PROPERTY_WRITE_MODE+" is needed");
		}
		if( flushIntervalMillis < 1 ) {
			throw new IllegalArgumentException(PROPERTY_FLUSH_INTERVAL+" must be at least 1: "+flushIntervalMillis);
		}
		if( maxDirtyBytes < 1 ) {
			throw new IllegalArgumentException(PROPERTY_MAX_DIRTY_BYTES+" must be at least 1: "+maxDirtyBytes);
		}
		if( flushRetryLimit < 0 ) {
			throw new IllegalArgumentException(PROPERTY_FLUSH_RETRY_LIMIT+" must be 0 or more: "+flushRetryLimit);
		}
		if( revalidateIntervalMillis < 1 ) {
			throw new IllegalArgumentException(PROPERTY_REVALIDATE_INTERVAL+" must be at least 1: "+revalidateIntervalMillis);
		}
		this.writeMode = writeMode;
		this.flushIntervalMillis = flushIntervalMillis;
		this.maxDirtyBytes = maxDirtyBytes;
		this.flushRetryLimit = flushRetryLimit;
		this.revalidate = revalidate;
		this.revalidateIntervalMillis = revalidateIntervalMillis;
		this.revalidateNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(revalidateIntervalMillis);
		this.behind = writeMode == WriteMode.BEHIND ? new WriteBehind(this, flushIntervalMillis, maxDirtyBytes, flushRetryLimit) : null;
		this.backing = backing;
		this.backingCanonical = backing.getCanonicalPath();
		this.maxCachedFiles = maxCachedFiles;
		this.maxFileBytes = maxFileBytes;
		this.label = label == null || label.isBlank() ? null : label.trim();
		this.content = new ExpiringCache<>(maxCachedFiles);
		this.listings = new ExpiringCache<>(maxCachedFiles);
		this.folders = new ExpiringCache<>(maxCachedFiles);
		this.absent = new ExpiringCache<>(maxCachedFiles);
		this.bigFolders = new ExpiringCache<>(maxCachedFiles);
		this.atomicReplace = backing.getCapabilities().atomicReplace();
		this.root = new CachingFileSource(this, view, "/", backing);
		this.current = root;
	}

	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes, String label,
			WriteMode writeMode, long flushIntervalMillis, long maxDirtyBytes) throws IOException {
		this(backing, maxCachedFiles, maxFileBytes, label, writeMode, flushIntervalMillis, maxDirtyBytes,
				DEFAULT_FLUSH_RETRY_LIMIT, DEFAULT_REVALIDATE, DEFAULT_REVALIDATE_INTERVAL_MILLIS);
	}

	/** the defaults for how changes are written: {@link #DEFAULT_WRITE_MODE} with {@link #DEFAULT_FLUSH_INTERVAL_MILLIS} and {@link #DEFAULT_MAX_DIRTY_BYTES} */
	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes, String label) throws IOException {
		this(backing, maxCachedFiles, maxFileBytes, label, DEFAULT_WRITE_MODE, DEFAULT_FLUSH_INTERVAL_MILLIS, DEFAULT_MAX_DIRTY_BYTES);
	}

	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes) throws IOException {
		this(backing, maxCachedFiles, maxFileBytes, null);
	}

	/**
	 * A caching file system with its settings read from properties. A setting that is missing has its default; one that
	 * is not valid throws {@link IllegalArgumentException} saying which.
	 *
	 * @param backing the folder that is kept
	 * @param settings {@link #PROPERTY_MAX_CACHED_FILES}, {@link #PROPERTY_MAX_FILE_BYTES}, {@link #PROPERTY_WRITE_MODE}
	 *        ("through" or "behind"), {@link #PROPERTY_FLUSH_INTERVAL} (milliseconds), {@link #PROPERTY_MAX_DIRTY_BYTES},
	 *        {@link #PROPERTY_FLUSH_RETRY_LIMIT}, {@link #PROPERTY_REVALIDATE}, {@link #PROPERTY_REVALIDATE_INTERVAL}
	 *        (milliseconds) and {@link #PROPERTY_LABEL}; null for all defaults
	 * @throws IOException if backing is not a folder
	 */
	public static CachingFileSourceFactory of(FileSource backing, Properties settings) throws IOException {
		Properties p = settings == null ? new Properties() : settings;
		String mode = p.getProperty(PROPERTY_WRITE_MODE);
		WriteMode writeMode = DEFAULT_WRITE_MODE;
		if( mode != null && !mode.isBlank() ) {
			try {
				writeMode = WriteMode.valueOf(mode.trim().toUpperCase(java.util.Locale.ROOT));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException(PROPERTY_WRITE_MODE+" must be through or behind: "+mode);
			}
		}
		return new CachingFileSourceFactory(backing,
				(int) number(p, PROPERTY_MAX_CACHED_FILES, DEFAULT_MAX_CACHED_FILES),
				number(p, PROPERTY_MAX_FILE_BYTES, DEFAULT_MAX_FILE_BYTES),
				p.getProperty(PROPERTY_LABEL),
				writeMode,
				number(p, PROPERTY_FLUSH_INTERVAL, DEFAULT_FLUSH_INTERVAL_MILLIS),
				number(p, PROPERTY_MAX_DIRTY_BYTES, DEFAULT_MAX_DIRTY_BYTES),
				(int) number(p, PROPERTY_FLUSH_RETRY_LIMIT, DEFAULT_FLUSH_RETRY_LIMIT),
				flag(p, PROPERTY_REVALIDATE, DEFAULT_REVALIDATE),
				number(p, PROPERTY_REVALIDATE_INTERVAL, DEFAULT_REVALIDATE_INTERVAL_MILLIS));
	}

	private static boolean flag(Properties p, String name, boolean fallback) {
		String text = p.getProperty(name);
		if( text == null || text.isBlank() ) {
			return fallback;
		}
		String t = text.trim().toLowerCase(java.util.Locale.ROOT);
		if( t.equals("true") ) {
			return true;
		}
		if( t.equals("false") ) {
			return false;
		}
		throw new IllegalArgumentException(name+" must be true or false: "+text);
	}

	private static long number(Properties p, String name, long fallback) {
		String text = p.getProperty(name);
		if( text == null || text.isBlank() ) {
			return fallback;
		}
		try {
			return Long.parseLong(text.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(name+" must be a whole number: "+text);
		}
	}

	/** the default sizes, and how changes are written as given */
	public CachingFileSourceFactory(FileSource backing, WriteMode writeMode) throws IOException {
		this(backing, DEFAULT_MAX_CACHED_FILES, DEFAULT_MAX_FILE_BYTES, null, writeMode, DEFAULT_FLUSH_INTERVAL_MILLIS, DEFAULT_MAX_DIRTY_BYTES);
	}

	/** the defaults: {@link #DEFAULT_MAX_CACHED_FILES} files of up to {@link #DEFAULT_MAX_FILE_BYTES} bytes */
	public CachingFileSourceFactory(FileSource backing) throws IOException {
		this(backing, DEFAULT_MAX_CACHED_FILES, DEFAULT_MAX_FILE_BYTES);
	}

	/** a caching file system holds memory and a thread that belong to this process, so it is made again, not read back */
	private void readObject(java.io.ObjectInputStream in) throws java.io.IOException, ClassNotFoundException {
		throw new java.io.InvalidObjectException("A caching file system can't be read back: make a new one");
	}

	/** @return the top of this file system */
	public FileSource root() {
		return root;
	}

	/** @return the folder that is kept */
	public FileSource getBacking() {
		return backing;
	}

	public int getMaxCachedFiles() {
		return maxCachedFiles;
	}

	public long getMaxFileBytes() {
		return maxFileBytes;
	}

	public WriteMode getWriteMode() {
		return writeMode;
	}

	public long getFlushIntervalMillis() {
		return flushIntervalMillis;
	}

	public long getMaxDirtyBytes() {
		return maxDirtyBytes;
	}

	public int getFlushRetryLimit() {
		return flushRetryLimit;
	}

	public boolean isRevalidate() {
		return revalidate;
	}

	public long getRevalidateIntervalMillis() {
		return revalidateIntervalMillis;
	}

	/**
	 * @return whether sends failed more than {@link #getFlushRetryLimit()} times in a row, so every write, sync and
	 *         close now throws the last error; what was waiting stays in memory
	 */
	public boolean isStopped() {
		return behind != null && behind.isStopped();
	}

	/** @return how many files are waiting to be sent to the backing file system (always 0 in write-through mode) */
	public int getDirtyFileCount() {
		return behind == null ? 0 : behind.dirtyFiles();
	}

	/** @return how many bytes are waiting to be sent to the backing file system (always 0 in write-through mode) */
	public long getDirtyBytes() {
		return behind == null ? 0 : behind.dirtyBytes();
	}

	/**
	 * Sends everything that is waiting to the backing file system, in order, and makes it durable as far as the backing
	 * file system can. It returns when that is done. Calls that arrive while one is sending share the next one.
	 *
	 * @throws IOException if a file can't be written; what was not sent stays waiting
	 */
	public void sync() throws IOException {
		if( behind != null ) {
			behind.flush(true);
		}
	}

	/** @return what the cache of file contents has done: hits are reads served from memory */
	public ExpiringCache.Stats contentStats() {
		return content.stats();
	}

	/** @return what the cache of folder listings has done */
	public ExpiringCache.Stats listingStats() {
		return listings.stats();
	}

	// ---- what is kept

	/**
	 * The content of a file, from memory when it is kept, else read from the backing file system and kept.
	 *
	 * @param path the path of the file in this file system
	 * @param real the file in the backing file system
	 * @return the content (the caller must not change it), or null when the file is larger than
	 *         {@link #getMaxFileBytes()} and is to be read from the backing file system
	 * @throws IOException if the file can't be read
	 */
	byte [] contentOf(String path, FileSource real) throws IOException {
		if( behind != null ) {
			WriteBehind.Dirty waiting = behind.get(path);
			if( waiting != null ) {
				return waiting.data;
			}
		}
		Loaded loaded;
		ExpiringCache.Kept<Loaded> kept = content.get(path);
		if( kept != null && stillCurrent(path, real, kept.value()) ) {
			loaded = kept.value();
		} else {
			long generation = content.generation();
			long stamp = changes.get();
			loaded = load(real);
			if( changes.get() == stamp ) {
				content.put(path, loaded, ExpiringCache.FOREVER_NANOS, generation);
			}
		}
		return loaded.data == TOO_LARGE ? null : loaded.data;
	}

	/** what was kept for a file, and what the backing file system said about the file when it was */
	private static final class Loaded {
		final byte [] data;
		final long length;
		final long modified;
		/** when the file was last checked against the backing file system (System.nanoTime) */
		volatile long checked;

		Loaded(byte [] data, long length, long modified) {
			this.data = data;
			this.length = length;
			this.modified = modified;
			this.checked = System.nanoTime();
		}
	}

	/**
	 * With revalidate on, a file kept for longer than revalidateInterval is checked against the backing file system:
	 * if its length or last-modified time changed, someone else changed it, so what is kept is dropped and the file is
	 * read again.
	 */
	private boolean stillCurrent(String path, FileSource real, Loaded loaded) {
		if( !revalidate ) {
			return true;
		}
		long now = System.nanoTime();
		if( now-loaded.checked < revalidateNanos ) {
			return true;
		}
		try {
			if( real.length() == loaded.length && real.lastModified() == loaded.modified ) {
				loaded.checked = now;
				return true;
			}
		} catch (IOException e) {
			// (it can't be checked, so it is read again)
		}
		changed(path);
		return false;
	}

	private Loaded load(FileSource real) throws IOException {
		// (what the backing file system says is taken before the file is read, so a change during the read is found by the next check)
		long length = revalidate ? real.length() : 0;
		long modified = revalidate ? real.lastModified() : 0;
		try (InputStream in = real.getInputStream()) {
			// (one byte more than is kept tells a file that is too large from one that just fits)
			byte [] data = in.readNBytes((int) maxFileBytes+1);
			return new Loaded(data.length > maxFileBytes ? TOO_LARGE : data, length, modified);
		}
	}

	/**
	 * The names in a folder, from memory when they are kept, else read from the backing file system and kept.
	 *
	 * @param path the path of the folder in this file system
	 * @param real the folder in the backing file system
	 * @return the names (the caller must not change them); null if real is not a folder or can't be listed
	 */
	String [] namesIn(String path, FileSource real) throws IOException {
		// (the files that wait are looked at before the backing file system's names: a file that is sent in between is
		// in the names, because what is kept for the folder is dropped before the file stops waiting)
		java.util.List<String> waiting = behind == null ? java.util.Collections.emptyList() : behind.dirtyNamesIn(path);
		String [] names;
		ExpiringCache.Kept<String[]> kept = listings.get(path);
		if( kept != null ) {
			names = kept.value();
		} else {
			names = loadNames(path, real);
		}
		if( names == null || behind == null ) {
			return names;
		}
		for(String name : names) {
			if( WriteBehind.hidden(name) ) {
				names = java.util.Arrays.stream(names).filter(n -> !WriteBehind.hidden(n)).toArray(String[]::new);
				break;
			}
		}
		// (the kept names are the backing file system's: files that are waiting are added when they are asked for)
		if( waiting.isEmpty() ) {
			return names;
		}
		java.util.Set<String> all = new java.util.LinkedHashSet<>(java.util.Arrays.asList(names));
		all.addAll(waiting);
		return all.toArray(new String[0]);
	}

	// ---- write-behind

	/** @return what is waiting to be sent for this file; null if nothing is, or in write-through mode */
	WriteBehind.Dirty waiting(String path) {
		return behind == null ? null : behind.get(path);
	}

	/** @return whether files are queued and sent later */
	boolean isBehind() {
		return behind != null;
	}

	/** sends everything that is waiting, so that what follows reaches the backing file system after it */
	void settle() throws IOException {
		if( behind != null ) {
			behind.flushIfDirty();
		}
	}

	/** sends everything that is waiting if this file is one of them, as {@link #settle()} */
	void settle(String path) throws IOException {
		if( behind != null && behind.get(path) != null ) {
			behind.flushIfDirty();
		}
	}

	/** called by the thread that sends: the file now has this content in the backing file system */
	void sent(String path, byte [] data, boolean latest) {
		changes.incrementAndGet();
		// (the file is in the backing file system now)
		absent.remove(path);
		sentLog.add(path);
		bigFolders.remove(path);
		String parent = VirtualFileSourceFactory.parentPath(path);
		if( parent != null ) {
			// (the names kept for the folder gain this file's name, instead of being dropped and loaded again: many
			// writers in one folder would otherwise list it again for every file that is sent)
			ExpiringCache.Kept<String[]> kept = listings.get(parent);
			if( kept != null ) {
				String name = path.substring(path.lastIndexOf('/')+1);
				if( !java.util.Arrays.asList(kept.value()).contains(name) ) {
					String [] more = java.util.Arrays.copyOf(kept.value(), kept.value().length+1);
					more[more.length-1] = name;
					listings.put(parent, more, ExpiringCache.FOREVER_NANOS, listings.generation());
				}
			}
		}
		if( latest ) {
			try {
				FileSource real = revalidate ? realFor(path) : null;
				content.put(path, new Loaded(data, real == null ? 0 : real.length(), real == null ? 0 : real.lastModified()),
						ExpiringCache.FOREVER_NANOS, content.generation());
			} catch (IOException e) {
				// (not kept: the next read loads it)
			}
		}
	}

	/** @return true if this path is known to be a file in this file system, without asking the backing file system */
	boolean knownFile(String path) {
		return waiting(path) != null || content.get(path) != null;
	}

	/** @return true if the file is known to exist in the backing file system (it was read from it or sent to it) */
	boolean knownToExist(String path) {
		return content.get(path) != null;
	}

	/** @return whether the backing file system replaces a file in one step */
	boolean canReplaceInOneStep() {
		return atomicReplace;
	}

	/** is the path a folder; a folder that is seen to be one is remembered, until something changes there */
	private boolean isFolder(String path, FileSource real) throws IOException {
		if( folders.get(path) != null ) {
			return true;
		}
		String parent = VirtualFileSourceFactory.parentPath(path);
		String [] names = parent == null ? null : listedNames(parent, real.getParentFile());
		if( names != null && !java.util.Arrays.asList(names).contains(path.substring(path.lastIndexOf('/')+1)) ) {
			// (the folder's names are known and the file is not one of them)
			rememberAbsent(path);
			return false;
		}
		if( !real.exists() ) {
			rememberAbsent(path);
			return false;
		}
		return isFolderKnown(path, real);
	}

	private void rememberAbsent(String path) {
		long generation = absent.generation();
		long stamp = changes.get();
		if( changes.get() == stamp ) {
			absent.put(path, Boolean.TRUE, ExpiringCache.FOREVER_NANOS, generation);
		}
	}

	/**
	 * The names in a folder of the backing file system if they are kept, or if the folder is small enough to load and keep
	 * them (a file that is opened for writing is then found to be new, or not, without asking about it alone).
	 *
	 * @return null if they are not known and not loaded
	 */
	private String [] listedNames(String path, FileSource real) throws IOException {
		ExpiringCache.Kept<String[]> kept = listings.get(path);
		if( kept != null ) {
			return kept.value();
		}
		if( real == null || bigFolders.get(path) != null || !isFolderKnown(path, real) ) {
			// (a folder that does not exist has no names)
			return null;
		}
		String [] names = loadNames(path, real);
		if( names == null ) {
			return null;
		}
		if( names.length > MAX_NAMES_FOR_NEW_FILES ) {
			bigFolders.put(path, Boolean.TRUE, ExpiringCache.FOREVER_NANOS, bigFolders.generation());
			return null;
		}
		return names;
	}

	/** @return true if the file was seen not to exist in the backing file system and nothing has changed it since */
	boolean knownAbsent(String path) {
		return absent.get(path) != null;
	}

	/** is the folder one; asks the backing file system only if it was not seen to be one */
	private boolean isFolderKnown(String path, FileSource real) throws IOException {
		if( path == null || path.equals("/") ) {
			return real != null;
		}
		if( folders.get(path) != null || listings.get(path) != null ) {
			return true;
		}
		long generation = folders.generation();
		long stamp = changes.get();
		if( real == null || !real.isDirectory() ) {
			return false;
		}
		if( changes.get() == stamp ) {
			folders.put(path, Boolean.TRUE, ExpiringCache.FOREVER_NANOS, generation);
		}
		return true;
	}

	/**
	 * A stream for writing a file in write-behind mode: what is written is held until the stream is closed, and then
	 * waits to be sent to the backing file system. A file that would pass {@link #getMaxFileBytes()} is written through
	 * to the backing file system instead, after everything waiting has been sent.
	 */
	OutputStream behindStream(String path, FileSource real, boolean append) throws IOException {
		if( !knownFile(path) && isFolder(path, real) ) {
			throw new FileNotFoundException(path+": is a folder");
		}
		if( !isFolderKnown(VirtualFileSourceFactory.parentPath(path), real.getParentFile()) ) {
			throw new FileNotFoundException(path+": the folder it is in does not exist");
		}
		byte [] base = new byte[0];
		if( append && (knownFile(path) || real.exists()) ) {
			base = contentOf(path, real);
			if( base == null ) {
				// (too large to keep: it is appended to in the backing file system, after what is waiting)
				settle();
				return forgetting(real.getOutputStream(true), path);
			}
		}
		return new BehindStream(path, real, append, base);
	}

	private class BehindStream extends OutputStream implements Syncable {
		private final String path;
		private final FileSource real;
		private final boolean append;
		/** what the file held when it was opened for append, which is kept in front of what is written */
		private final byte [] base;
		private java.io.ByteArrayOutputStream added = new java.io.ByteArrayOutputStream();
		/** set when the file grew past maxFileBytes: everything after goes straight to the backing file system */
		private OutputStream through;
		private boolean closedIt;

		BehindStream(String path, FileSource real, boolean append, byte [] base) {
			this.path = path;
			this.real = real;
			this.append = append;
			// (a file that is too large to keep is appended to in the backing file system from the start)
			this.base = base;
		}

		private void check() throws IOException {
			if( closedIt ) {
				throw new IOException("Stream closed: "+path);
			}
		}

		private void room(int more) throws IOException {
			if( through == null && (long) base.length+added.size()+more > maxFileBytes ) {
				settle();
				changed(path);
				through = real.getOutputStream(append);
				added.writeTo(through);
				added = null;
			}
		}

		@Override
		public void write(int b) throws IOException {
			check();
			room(1);
			if( through != null ) {
				through.write(b);
			} else {
				added.write(b);
			}
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			check();
			room(len);
			if( through != null ) {
				through.write(b, off, len);
			} else {
				added.write(b, off, len);
			}
		}

		@Override
		public void flush() throws IOException {
			check();
			if( through != null ) {
				through.flush();
			}
		}

		private void publish() throws IOException {
			byte [] mine = added.toByteArray();
			byte [] all = new byte[base.length+mine.length];
			System.arraycopy(base, 0, all, 0, base.length);
			System.arraycopy(mine, 0, all, base.length, mine.length);
			behind.put(path, all);
			// (queuing content changes nothing in the backing file system, so what is kept about its names, folders and
			// absent files stays; only what is kept of this file's content goes)
			if( knownAbsent(path) ) {
				behind.markNew(path);
			}
			changes.incrementAndGet();
			content.remove(path);
		}

		/** sends what was written to the backing file system and makes it durable: the file is no longer waiting */
		@Override
		public void sync() throws IOException {
			check();
			if( through != null ) {
				if( through instanceof Syncable ) {
					((Syncable) through).sync();
				}
			} else {
				publish();
				behind.flush(true);
			}
		}

		@Override
		public void close() throws IOException {
			if( closedIt ) {
				return;
			}
			closedIt = true;
			if( through != null ) {
				try {
					through.close();
				} finally {
					changed(path);
				}
			} else {
				publish();
			}
		}
	}

	/** the paths of the last files that were sent; a circular buffer */
	private static final class SentLog {
		private final String [] paths = new String[4096];
		private long count;

		synchronized long add(String path) {
			paths[(int) (count % paths.length)] = path;
			return ++count;
		}

		synchronized long count() {
			return count;
		}

		/** @return the paths sent after count was read, or null if so many were sent that some are lost */
		synchronized java.util.List<String> since(long from) {
			if( count-from > paths.length ) {
				return null;
			}
			java.util.List<String> ret = new java.util.ArrayList<>();
			for(long n = from; n < count; n++) {
				ret.add(paths[(int) (n % paths.length)]);
			}
			return ret;
		}
	}

	/**
	 * Reads the names in a folder and keeps them. Files that were sent while it was read are added, as the read may or
	 * may not have seen them; the names are not kept if something else changed the folder meanwhile.
	 */
	private String [] loadNames(String path, FileSource real) throws IOException {
		long generation = listings.generation();
		long mark = structure.get();
		long sentBefore = sentLog.count();
		String [] names = real.list();
		if( names == null || structure.get() != mark ) {
			return names;
		}
		java.util.List<String> sent = sentLog.since(sentBefore);
		if( sent == null ) {
			return names;
		}
		java.util.Set<String> all = null;
		for(String p : sent) {
			if( path.equals(VirtualFileSourceFactory.parentPath(p)) ) {
				if( all == null ) {
					all = new java.util.LinkedHashSet<>(java.util.Arrays.asList(names));
				}
				all.add(p.substring(p.lastIndexOf('/')+1));
			}
		}
		if( all != null ) {
			names = all.toArray(new String[0]);
		}
		if( names.length <= MAX_NAMES_FOR_NEW_FILES && structure.get() == mark ) {
			listings.put(path, names, ExpiringCache.FOREVER_NANOS, generation);
		}
		return names;
	}

	/** what is kept for a file or folder that was just changed, and for the folder it is in, is forgotten */
	void changed(String path) {
		changes.incrementAndGet();
		structure.incrementAndGet();
		content.remove(path);
		listings.remove(path);
		folders.remove(path);
		absent.remove(path);
		String parent = VirtualFileSourceFactory.parentPath(path);
		if( parent != null ) {
			listings.remove(parent);
		}
	}

	/** a folder and everything in it that was made (or any name that leads to it), and every folder above it */
	void changedWithAncestors(String path) {
		String p = path;
		while( true ) {
			changed(p);
			if( p.equals("/") ) {
				break;
			}
			p = VirtualFileSourceFactory.parentPath(p);
			if( p == null ) {
				break;
			}
		}
	}

	/** something changed that can't be followed path by path (a folder was moved), so everything is forgotten */
	void changedEverywhere() {
		changes.incrementAndGet();
		structure.incrementAndGet();
		content.clear();
		listings.clear();
		folders.clear();
		absent.clear();
		bigFolders.clear();
	}

	// ---- paths

	FileSource realFor(String path) throws IOException {
		FileSource ret = backing;
		for(String part : path.split("/")) {
			if( !part.isEmpty() ) {
				ret = ret.getChild(part);
			}
		}
		return ret;
	}

	/** the path in this file system of a path in the backing file system, or null if it is outside the backing folder */
	String virtualOf(String canonical) {
		if( !isSameOrDescendant(backingCanonical, canonical) ) {
			return null;
		}
		String rest = canonical.substring(Math.min(canonical.length(), backingCanonical.length())).replace('\\', '/');
		return rest.isEmpty() ? "/" : rest.startsWith("/") ? rest : "/"+rest;
	}

	static String join(String folder, String name) {
		return folder.endsWith("/") ? folder+name : folder+"/"+name;
	}

	FileSource child(String folder, String name, FileSource realFolder) throws IOException {
		return new CachingFileSource(this, view, join(folder, name), realFolder.getChild(name));
	}

	private class View implements FileSourceTree {
		private static final long serialVersionUID = 1L;

		@Override
		public FileSource createFileSource(String path) throws IOException {
			return CachingFileSourceFactory.this.createFileSource(path);
		}

		@Override
		public FileSource inTree(String path, FileSource file) throws IOException {
			return new CachingFileSource(CachingFileSourceFactory.this, this, path, file);
		}

		@Override
		public java.util.Set<String> connectionsIn(String folder) {
			return java.util.Collections.emptySet();
		}

		@Override
		public String parentPath(String path) {
			return VirtualFileSourceFactory.parentPath(path);
		}

		@Override
		public String join(String folder, String name) {
			return CachingFileSourceFactory.join(folder, name);
		}
	}

	// ---- the file system

	@Override
	public FileSource createFileSource(String fullPath) throws IOException {
		String base = fullPath.startsWith("/") ? fullPath : current.getAbsolutePath()+"/"+fullPath;
		String path = VirtualFileSourceFactory.logicalPath(base);
		if( path.isEmpty() ) {
			path = "/";
		}
		return path.equals("/") ? root : new CachingFileSource(this, view, path, realFor(path));
	}

	@Override
	public FileSource[] listRoots() throws IOException {
		return new FileSource[] {root};
	}

	@Override
	public FileSource getCurrentDirectory() throws IOException {
		return current;
	}

	@Override
	public void setCurrentDirectory(FileSource dir) throws IOException {
		if( !(dir instanceof CachingFileSource) || ((CachingFileSource) dir).factory() != this ) {
			throw new IOException("The current folder has to be a file of this file system");
		}
		current = dir;
	}

	@Override
	public FileSource getTempDirectory() throws IOException {
		FileSource tmp = createFileSource("/tmp");
		if( !tmp.exists() ) {
			tmp.mkdirs();
		}
		return tmp;
	}

	@Override
	public boolean isVersionSupported() {
		return false;
	}

	@Override
	public String getTypeId() {
		return FACTORY_ID;
	}

	@Override
	public boolean isConnected() {
		return true;
	}

	@Override
	protected boolean connectImpl() throws IOException {
		return true;
	}

	/** sends everything that is waiting to the backing file system and ends the thread that sends; after this nothing more can be written in write-behind mode */
	@Override
	protected void disConnectImpl() throws IOException {
		if( behind != null ) {
			behind.close();
		}
	}

	@Override
	public FileSourceFactory createThreadSafeCopy() {
		return this;
	}

	@Override
	public Properties getConnectProperties() {
		Properties ret = new Properties();
		ret.setProperty("backing", backing.getAbsolutePath());
		if( label != null ) {
			ret.setProperty(PROPERTY_LABEL, label);
		}
		ret.setProperty(PROPERTY_MAX_CACHED_FILES, Integer.toString(maxCachedFiles));
		ret.setProperty(PROPERTY_MAX_FILE_BYTES, Long.toString(maxFileBytes));
		ret.setProperty(PROPERTY_WRITE_MODE, writeMode.name().toLowerCase());
		ret.setProperty(PROPERTY_FLUSH_INTERVAL, Long.toString(flushIntervalMillis));
		ret.setProperty(PROPERTY_MAX_DIRTY_BYTES, Long.toString(maxDirtyBytes));
		ret.setProperty(PROPERTY_FLUSH_RETRY_LIMIT, Integer.toString(flushRetryLimit));
		ret.setProperty(PROPERTY_REVALIDATE, Boolean.toString(revalidate));
		ret.setProperty(PROPERTY_REVALIDATE_INTERVAL, Long.toString(revalidateIntervalMillis));
		return ret;
	}

	@Override
	public void setConnectionProperties(URL url) {
	}

	@Override
	public void setConnectionProperties(Properties prop) {
	}

	@Override
	public String getTitle() {
		return label == null ? FACTORY_ID : FACTORY_ID+":"+label;
	}

	@Override
	public String getURL() {
		return FACTORY_ID+"://";
	}

	@Override
	public char getPathSeparatorChar() {
		return ':';
	}

	@Override
	public char getSeparatorChar() {
		return '/';
	}

	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, FileSource existingFile) throws IOException {
		settle();
		FileSource real = linkable(newFileLink);
		real.getFileSourceFactory().createSymbolicLink(real, DelegatingFileSource.unwrap(existingFile));
		changedAfterLink(newFileLink);
		return newFileLink;
	}

	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, String linkText) throws IOException {
		settle();
		FileSource real = linkable(newFileLink);
		real.getFileSourceFactory().createSymbolicLink(real, linkText);
		changedAfterLink(newFileLink);
		return newFileLink;
	}

	@Override
	public FileSource createLink(FileSource newFileLink, FileSource existingFile) throws IOException {
		settle();
		FileSource real = linkable(newFileLink);
		real.getFileSourceFactory().createLink(real, DelegatingFileSource.unwrap(existingFile));
		changedAfterLink(newFileLink);
		return newFileLink;
	}

	private FileSource linkable(FileSource newFileLink) throws IOException {
		if( !(newFileLink instanceof CachingFileSource) || ((CachingFileSource) newFileLink).factory() != this ) {
			throw new IOException("A link in a caching file system is made at a file of that file system");
		}
		return DelegatingFileSource.unwrap(newFileLink);
	}

	private void changedAfterLink(FileSource newFileLink) {
		changed(newFileLink.getAbsolutePath());
	}

	/** a stream for writing that forgets what is kept for its file when it is closed (and was forgotten when it was opened) */
	java.io.OutputStream forgetting(java.io.OutputStream out, String path) {
		changed(path);
		class Forgetting extends java.io.OutputStream implements Syncable {
			@Override
			public void sync() throws IOException {
				if( out instanceof Syncable ) {
					((Syncable) out).sync();
				}
			}

			@Override
			public void write(int b) throws IOException {
				out.write(b);
			}

			@Override
			public void write(byte[] b, int off, int len) throws IOException {
				out.write(b, off, len);
			}

			@Override
			public void flush() throws IOException {
				out.flush();
			}

			@Override
			public void close() throws IOException {
				try {
					out.close();
				} finally {
					changed(path);
				}
			}
		}
		return new Forgetting();
	}

}
