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

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.Syncable;
import us.bringardner.parley.files.cache.CachingFileSourceFactory.WriteMode;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/**
 * Write-behind: a file that was written waits in memory and is sent to the backing folder later. The tests that look
 * at what the backing folder holds use a long flush interval, so nothing is sent until the test says so.
 */
public class CachingFileSourceBehindTest {

	private static final long LONG = 600_000;

	@TempDir
	File temp;

	private MemoryFileSourceFactory mem;
	private final List<CachingFileSourceFactory> opened = new ArrayList<>();
	private final List<ExecutorService> pools = new ArrayList<>();

	@AfterEach
	public void tearDown() throws IOException {
		for(ExecutorService pool : pools) {
			pool.shutdownNow();
		}
		IOException failure = null;
		for(CachingFileSourceFactory f : opened) {
			try {
				f.disConnect();
			} catch (IOException e) {
				failure = e;
			}
		}
		if( mem != null ) {
			mem.disConnect();
		}
		assertNull(failure);
		assertFalse(flushThreadAlive(), "closing the file systems ended their threads");
	}

	private static boolean flushThreadAlive() {
		long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
		do {
			boolean found = false;
			for(Thread t : Thread.getAllStackTraces().keySet()) {
				found |= t.isAlive() && t.getName().equals("caching-file-source-flush");
			}
			if( !found ) {
				return false;
			}
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return true;
			}
		} while( System.nanoTime() < end );
		return true;
	}

	private FileSource backing(String kind) throws IOException {
		FileSource dir;
		if( kind.equals("memory") ) {
			mem = new MemoryFileSourceFactory();
			mem.connect(new Properties());
			dir = mem.listRoots()[0].getChild("data");
			assertTrue(dir.mkdirs());
		} else {
			File f = new File(temp, "data");
			assertTrue(f.mkdirs());
			dir = FileSource.of(f);
		}
		write(dir.getChild("old.txt"), "old");
		return dir;
	}

	private CachingFileSourceFactory open(FileSource dir, long flushMillis, long maxDirty) throws IOException {
		return open(dir, 1000, 4L*1024*1024, flushMillis, maxDirty);
	}

	private CachingFileSourceFactory open(FileSource dir, int files, long bytes, long flushMillis, long maxDirty) throws IOException {
		CachingFileSourceFactory ret = new CachingFileSourceFactory(dir, files, bytes, null, WriteMode.BEHIND, flushMillis, maxDirty);
		opened.add(ret);
		return ret;
	}

	private static void write(FileSource f, String text) throws IOException {
		try (OutputStream out = f.getOutputStream()) {
			out.write(text.getBytes(StandardCharsets.UTF_8));
		}
	}

	private static String read(FileSource f) throws IOException {
		try (InputStream in = f.getInputStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static List<String> names(FileSource dir) throws IOException {
		List<String> ret = new ArrayList<>(Arrays.asList(dir.list()));
		ret.sort(null);
		return ret;
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aWrittenFileWaitsAndIsSeenAtOnceThroughTheFileSystem(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		FileSource n = fs.createFileSource("/n.txt");
		long before = System.currentTimeMillis();

		write(n, "new content");

		assertFalse(dir.getChild("n.txt").exists(), "it has not been sent");
		assertEquals(1, fs.getDirtyFileCount());
		assertEquals(11, fs.getDirtyBytes());
		assertTrue(n.exists());
		assertTrue(n.isFile());
		assertFalse(n.isDirectory());
		assertEquals(11, n.length());
		assertTrue(n.lastModified() >= before-1000);
		assertEquals("new content", read(n));
		assertEquals(Arrays.asList("n.txt", "old.txt"), names(fs.createFileSource("/")));
		assertEquals("new content", read(fs.createFileSource("/n.txt")), "another file object for it sees it too");

		fs.sync();

		assertEquals("new content", read(dir.getChild("n.txt")));
		assertEquals(0, fs.getDirtyFileCount());
		assertEquals(0, fs.getDirtyBytes());
		assertEquals("new content", read(n));
		assertEquals(Arrays.asList("n.txt", "old.txt"), names(fs.createFileSource("/")));
		assertEquals(Arrays.asList("n.txt", "old.txt"), names(dir));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileWrittenManyTimesIsSentOnceWithItsLatestContent(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		FileSource n = fs.createFileSource("/n.txt");
		write(n, "1");
		write(n, "22");
		write(n, "333");
		assertEquals(1, fs.getDirtyFileCount());
		assertEquals(3, fs.getDirtyBytes());
		fs.sync();
		assertEquals("333", read(dir.getChild("n.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void waitingFilesAreSentInTheBackgroundEveryInterval(String kind) throws IOException, InterruptedException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 50, 1024*1024);
		write(fs.createFileSource("/n.txt"), "later");
		long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
		while( !dir.getChild("n.txt").exists() && System.nanoTime() < end ) {
			Thread.sleep(10);
		}
		assertTrue(dir.getChild("n.txt").exists(), "the thread sent it");
		while( fs.getDirtyFileCount() > 0 && System.nanoTime() < end ) {
			Thread.sleep(10);
		}
		assertEquals(0, fs.getDirtyFileCount());
		assertEquals("later", read(dir.getChild("n.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void appendingToAWaitingFileAndToOneInTheBackingFolder(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);

		try (OutputStream out = fs.createFileSource("/old.txt").getOutputStream(true)) {
			out.write("+more".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("old", read(dir.getChild("old.txt")), "not sent yet");
		assertEquals("old+more", read(fs.createFileSource("/old.txt")));
		try (OutputStream out = fs.createFileSource("/old.txt").getOutputStream(true)) {
			out.write("+again".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("old+more+again", read(fs.createFileSource("/old.txt")));

		// (appending to a file that does not exist makes it)
		try (OutputStream out = fs.createFileSource("/made.txt").getOutputStream(true)) {
			out.write("x".getBytes(StandardCharsets.UTF_8));
		}
		fs.sync();
		assertEquals("old+more+again", read(dir.getChild("old.txt")));
		assertEquals("x", read(dir.getChild("made.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void anOpenStreamKeepsWhatItWasOpenedWith(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		FileSource old = fs.createFileSource("/old.txt");
		try (InputStream in = old.getInputStream()) {
			write(old, "replaced");
			assertEquals("old", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		assertEquals("replaced", read(old));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aChangeToTheFolderSendsWhatWaitsFirst(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);

		// rename
		write(fs.createFileSource("/a.txt"), "aaa");
		assertTrue(fs.createFileSource("/a.txt").renameTo(fs.createFileSource("/b.txt")));
		assertFalse(dir.getChild("a.txt").exists());
		assertEquals("aaa", read(dir.getChild("b.txt")));
		assertEquals(0, fs.getDirtyFileCount());

		// delete: the file is gone, and nothing sends it again
		write(fs.createFileSource("/c.txt"), "ccc");
		assertTrue(fs.createFileSource("/c.txt").delete());
		fs.sync();
		assertFalse(dir.getChild("c.txt").exists());
		assertFalse(fs.createFileSource("/c.txt").exists());

		// make a folder, write in it
		assertTrue(fs.createFileSource("/sub").mkdir());
		write(fs.createFileSource("/sub/d.txt"), "d");
		assertEquals(Arrays.asList("d.txt"), names(fs.createFileSource("/sub")));
		assertTrue(fs.createFileSource("/sub/d.txt").renameTo(fs.createFileSource("/sub/e.txt")));
		assertEquals(Arrays.asList("e.txt"), names(dir.getChild("sub")));

		// a file that is waiting exists, so it can not be created
		write(fs.createFileSource("/f.txt"), "f");
		assertFalse(fs.createFileSource("/f.txt").createNewFile());
		assertTrue(fs.createFileSource("/g.txt").createNewFile());
		assertEquals("f", read(dir.getChild("f.txt")));

		// a folder that moves takes what was written into it
		write(fs.createFileSource("/sub/h.txt"), "h");
		assertTrue(fs.createFileSource("/sub").renameTo(fs.createFileSource("/moved")));
		assertEquals(Arrays.asList("e.txt", "h.txt"), names(dir.getChild("moved")));
		assertEquals("h", read(fs.createFileSource("/moved/h.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void whatTheBackingFileSystemAnswersAboutAWaitingFileIsAnsweredAfterItIsSent(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		FileSource n = fs.createFileSource("/n.txt");
		write(n, "n");
		assertTrue(n.canRead(), "it was sent so the backing file system could answer");
		assertEquals(0, fs.getDirtyFileCount());
		assertEquals("n", read(dir.getChild("n.txt")));

		write(n, "nn");
		assertTrue(n.setLastModified(1_000_000_000_000L));
		assertEquals(0, fs.getDirtyFileCount());
		assertEquals(2, dir.getChild("n.txt").length());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aRandomAccessStreamSeesAndChangesWhatWaits(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		FileSource n = fs.createFileSource("/n.txt");
		write(n, "abc");

		try (IRandomAccessStream stream = n.getRandomAccessStream("rw")) {
			assertEquals('a', stream.read());
			stream.seek(1);
			stream.write('X');
		}
		assertEquals("aXc", read(n));
		assertEquals("aXc", read(dir.getChild("n.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void syncOnTheStreamSendsWhatWaits(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		write(fs.createFileSource("/other.txt"), "other");
		try (OutputStream out = fs.createFileSource("/n.txt").getOutputStream()) {
			out.write("half".getBytes(StandardCharsets.UTF_8));
			assertTrue(out instanceof Syncable);
			assertFalse(dir.getChild("n.txt").exists());
			((Syncable) out).sync();
			assertEquals("half", read(dir.getChild("n.txt")));
			assertEquals("other", read(dir.getChild("other.txt")), "everything that waited was sent, in order");
			out.write("+rest".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("half+rest", read(fs.createFileSource("/n.txt")));
		fs.sync();
		assertEquals("half+rest", read(dir.getChild("n.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileTooLargeToKeepIsWrittenThrough(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 10, 4, LONG, 1024*1024);
		write(fs.createFileSource("/small.txt"), "ab");
		try (OutputStream out = fs.createFileSource("/big.txt").getOutputStream()) {
			out.write("123".getBytes(StandardCharsets.UTF_8));
			assertFalse(dir.getChild("big.txt").exists(), "so far it fits, so it waits");
			out.write("456".getBytes(StandardCharsets.UTF_8));
			assertEquals("ab", read(dir.getChild("small.txt")), "what waited was sent before the big file was");
			out.write("789".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("123456789", read(dir.getChild("big.txt")));
		assertEquals("123456789", read(fs.createFileSource("/big.txt")));
		assertEquals(0, fs.getDirtyFileCount());

		// (appending to a file that is already too large goes straight to the backing file system)
		try (OutputStream out = fs.createFileSource("/big.txt").getOutputStream(true)) {
			out.write("0".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("1234567890", read(dir.getChild("big.txt")));
		assertEquals(0, fs.getDirtyFileCount());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileCanNotBeWrittenWhereItsFolderIsMissingOrItIsAFolder(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		assertThrows(IOException.class, () -> fs.createFileSource("/nowhere/n.txt").getOutputStream());
		assertTrue(fs.createFileSource("/folder").mkdir());
		assertThrows(IOException.class, () -> fs.createFileSource("/folder").getOutputStream());
		assertEquals(0, fs.getDirtyFileCount());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aWriterWaitsWhenTooMuchWaitsAndTheThreadMakesRoom(String kind) throws Exception {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 10);
		write(fs.createFileSource("/a.txt"), "12345678");
		assertFalse(dir.getChild("a.txt").exists());

		// (8 and 8 pass 10, so the second writer waits until the first is sent; the interval is far off,
		// so it is the wait that makes the thread send)
		ExecutorService pool = Executors.newSingleThreadExecutor();
		pools.add(pool);
		Future<?> second = pool.submit(() -> {
			write(fs.createFileSource("/b.txt"), "abcdefgh");
			return null;
		});
		second.get(20, TimeUnit.SECONDS);
		assertEquals("12345678", read(dir.getChild("a.txt")));
		fs.sync();
		assertEquals("abcdefgh", read(dir.getChild("b.txt")));

		// (a file larger than the limit goes in alone)
		write(fs.createFileSource("/c.txt"), "0123456789ABCDEF");
		fs.sync();
		assertEquals("0123456789ABCDEF", read(dir.getChild("c.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void closingSendsEverythingAndEndsTheThread(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		write(fs.createFileSource("/a.txt"), "a");
		write(fs.createFileSource("/b.txt"), "b");
		assertFalse(dir.getChild("a.txt").exists());

		fs.disConnect();

		assertEquals("a", read(dir.getChild("a.txt")));
		assertEquals("b", read(dir.getChild("b.txt")));
		assertFalse(flushThreadAlive());
		assertThrows(IOException.class, () -> write(fs.createFileSource("/c.txt"), "c"));
		fs.disConnect();
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void whatCouldNotBeSentStaysWaitingAndIsSentWhenItCan(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		assertTrue(fs.createFileSource("/sub").mkdir());
		write(fs.createFileSource("/sub/n.txt"), "n");
		write(fs.createFileSource("/o.txt"), "o");

		// (the folder goes behind the cache's back)
		FileSource sub = dir.getChild("sub");
		assertTrue(sub.delete());

		assertThrows(IOException.class, fs::sync);
		assertEquals(2, fs.getDirtyFileCount(), "nothing was lost");
		assertEquals("n", read(fs.createFileSource("/sub/n.txt")));

		assertTrue(sub.mkdir());
		fs.sync();
		assertEquals(0, fs.getDirtyFileCount());
		assertEquals("n", read(sub.getChild("n.txt")));
		assertEquals("o", read(dir.getChild("o.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void manyWritersAndSyncs(String kind) throws Exception {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 20, 1024*1024);
		int threads = 8;
		int files = 25;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		pools.add(pool);
		CountDownLatch go = new CountDownLatch(1);
		AtomicBoolean failed = new AtomicBoolean();
		List<Future<?>> all = new ArrayList<>();
		for(int t = 0; t < threads; t++) {
			int me = t;
			all.add(pool.submit(() -> {
				go.await();
				for(int idx = 0; idx < files; idx++) {
					FileSource f = fs.createFileSource("/t"+me+"_"+idx+".txt");
					write(f, "first "+me+" "+idx);
					write(f, "second "+me+" "+idx);
					if( idx % 5 == 0 ) {
						fs.sync();
					}
					if( !read(f).equals("second "+me+" "+idx) ) {
						failed.set(true);
					}
				}
				return null;
			}));
		}
		go.countDown();
		for(Future<?> f : all) {
			f.get(60, TimeUnit.SECONDS);
		}
		assertFalse(failed.get());
		fs.sync();
		assertEquals(0, fs.getDirtyFileCount());
		for(int t = 0; t < threads; t++) {
			for(int idx = 0; idx < files; idx++) {
				assertEquals("second "+t+" "+idx, read(dir.getChild("t"+t+"_"+idx+".txt")));
			}
		}
	}

	@Test
	public void thePropertiesAndCapabilities() throws IOException {
		File f = new File(temp, "caps");
		assertTrue(f.mkdirs());
		FileSource dir = FileSource.of(f);
		CachingFileSourceFactory fs = open(dir, 5000, 1234);
		assertEquals("behind", fs.getConnectProperties().getProperty(CachingFileSourceFactory.PROPERTY_WRITE_MODE));
		assertEquals("5000", fs.getConnectProperties().getProperty(CachingFileSourceFactory.PROPERTY_FLUSH_INTERVAL));
		assertEquals("1234", fs.getConnectProperties().getProperty(CachingFileSourceFactory.PROPERTY_MAX_DIRTY_BYTES));
		assertTrue(fs.root().getCapabilities().orderedOperations());
		// nothing was written, so no thread was started (tearDown checks that none is left)
		fs.sync();
	}

	@Test
	public void settingsAreReadFromProperties() throws IOException {
		File f = new File(temp, "props");
		assertTrue(f.mkdirs());
		FileSource dir = FileSource.of(f);

		CachingFileSourceFactory fs = CachingFileSourceFactory.of(dir, null);
		opened.add(fs);
		assertEquals(WriteMode.BEHIND, fs.getWriteMode());
		assertEquals(CachingFileSourceFactory.DEFAULT_MAX_CACHED_FILES, fs.getMaxCachedFiles());

		Properties p = new Properties();
		p.setProperty("writeMode", " Through ");
		p.setProperty("flushInterval", "250");
		p.setProperty("maxDirtyBytes", "2048");
		p.setProperty("maxCachedFiles", "7");
		p.setProperty("maxFileBytes", "99");
		p.setProperty("label", "mine");
		p.setProperty("flushRetryLimit", "3");
		p.setProperty("revalidate", "true");
		p.setProperty("revalidateInterval", "750");
		CachingFileSourceFactory set = CachingFileSourceFactory.of(dir, p);
		opened.add(set);
		assertEquals(WriteMode.THROUGH, set.getWriteMode());
		assertEquals(250, set.getFlushIntervalMillis());
		assertEquals(2048, set.getMaxDirtyBytes());
		assertEquals(7, set.getMaxCachedFiles());
		assertEquals(99, set.getMaxFileBytes());
		assertEquals(3, set.getFlushRetryLimit());
		assertTrue(set.isRevalidate());
		assertEquals(750, set.getRevalidateIntervalMillis());
		assertEquals("cache:mine", set.getTitle());
		assertEquals("mine", set.getConnectProperties().getProperty("label"));

		// (the properties it reports make the same file system)
		Properties again = set.getConnectProperties();
		again.remove("backing");
		CachingFileSourceFactory copy = CachingFileSourceFactory.of(dir, again);
		opened.add(copy);
		assertEquals(set.getConnectProperties(), copy.getConnectProperties());

		Properties bad = new Properties();
		bad.setProperty("writeMode", "later");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "writeMode");
		bad.setProperty("writeMode", "behind");
		bad.setProperty("flushInterval", "soon");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "flushInterval");
		bad.setProperty("flushInterval", "0");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "flushInterval 0");
		bad.setProperty("flushInterval", "5");
		bad.setProperty("revalidate", "maybe");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "revalidate");
		bad.setProperty("revalidate", "false");
		bad.setProperty("flushRetryLimit", "-1");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "flushRetryLimit");
		bad.setProperty("flushRetryLimit", "1");
		bad.setProperty("revalidateInterval", "0");
		assertThrows(IllegalArgumentException.class, () -> CachingFileSourceFactory.of(dir, bad), "revalidateInterval");
	}

	private static void waitUntil(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
		long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
		while( !done.getAsBoolean() && System.nanoTime() < end ) {
			Thread.sleep(10);
		}
		assertTrue(done.getAsBoolean(), what);
	}

	@Test
	public void theDelayBetweenRetriesDoublesUpToAMinute() {
		long second = TimeUnit.SECONDS.toNanos(1);
		assertEquals(second, WriteBehind.retryDelayNanos(second, 0));
		assertEquals(second, WriteBehind.retryDelayNanos(second, 1));
		assertEquals(2*second, WriteBehind.retryDelayNanos(second, 2));
		assertEquals(4*second, WriteBehind.retryDelayNanos(second, 3));
		assertEquals(32*second, WriteBehind.retryDelayNanos(second, 6));
		assertEquals(60*second, WriteBehind.retryDelayNanos(second, 7));
		assertEquals(60*second, WriteBehind.retryDelayNanos(second, 1000));
		// (an interval longer than the cap is never shortened)
		assertEquals(600*second, WriteBehind.retryDelayNanos(600*second, 5));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aSendThatFailsIsTriedAgainAndWhenItWorksNothingIsLost(String kind) throws Exception {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 20, 1024*1024);
		assertTrue(fs.createFileSource("/sub").mkdir());
		write(fs.createFileSource("/sub/n.txt"), "n");
		FileSource sub = dir.getChild("sub");
		assertTrue(sub.delete());

		// (the thread tries, fails and tries again, so the file is still waiting)
		Thread.sleep(300);
		assertEquals(1, fs.getDirtyFileCount());
		assertFalse(fs.isStopped());
		assertEquals("n", read(fs.createFileSource("/sub/n.txt")));

		assertTrue(sub.mkdir());
		waitUntil(() -> fs.getDirtyFileCount() == 0, "it was sent when the folder was back");
		assertEquals("n", read(sub.getChild("n.txt")));
		assertFalse(fs.isStopped());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void afterTheRetryLimitTheCacheStopsForGood(String kind) throws Exception {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(dir, 1000, 4L*1024*1024, null, WriteMode.BEHIND, 10, 1024*1024,
				2, false, 5000);
		assertTrue(fs.createFileSource("/sub").mkdir());
		write(fs.createFileSource("/sub/n.txt"), "n");
		write(fs.createFileSource("/o.txt"), "o");
		assertTrue(dir.getChild("sub").delete());

		// (the first try and two more fail, and then it stops)
		waitUntil(fs::isStopped, "it stopped");
		assertThrows(IOException.class, () -> write(fs.createFileSource("/p.txt"), "p"));
		assertThrows(IOException.class, fs::sync);
		assertThrows(IOException.class, () -> fs.createFileSource("/q.txt").createNewFile());
		assertEquals(2, fs.getDirtyFileCount(), "what waited is kept in memory");
		assertEquals("n", read(fs.createFileSource("/sub/n.txt")));
		assertEquals("o", read(fs.createFileSource("/o.txt")));
		assertFalse(dir.getChild("o.txt").exists());

		assertThrows(IOException.class, fs::disConnect);
		assertFalse(flushThreadAlive(), "the thread has ended");
	}

	@Test
	public void aRetryLimitOfZeroStopsAtTheFirstFailure() throws Exception {
		FileSource dir = backing("local");
		CachingFileSourceFactory fs = new CachingFileSourceFactory(dir, 1000, 4L*1024*1024, null, WriteMode.BEHIND, LONG, 1024*1024,
				0, false, 5000);
		assertTrue(fs.createFileSource("/sub").mkdir());
		write(fs.createFileSource("/sub/n.txt"), "n");
		assertTrue(dir.getChild("sub").delete());
		assertThrows(IOException.class, fs::sync);
		assertTrue(fs.isStopped());
		assertThrows(IOException.class, fs::disConnect);
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileChangedByAnotherWriterIsSeenWhenRevalidateIsOn(String kind) throws Exception {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(dir, 1000, 4L*1024*1024, null, WriteMode.BEHIND, LONG, 1024*1024,
				10, true, 1000);
		opened.add(fs);
		FileSource old = fs.createFileSource("/old.txt");
		assertEquals("old", read(old));

		write(dir.getChild("old.txt"), "changed outside");
		assertEquals("old", read(old), "trusted until the interval has passed");
		Thread.sleep(1100);
		assertEquals("changed outside", read(old));

		// (a file this cache sent is checked the same way)
		write(old, "ours");
		fs.sync();
		assertEquals("ours", read(old));
		write(dir.getChild("old.txt"), "theirs, longer");
		Thread.sleep(1100);
		assertEquals("theirs, longer", read(old));

		// (a file that waits is never reloaded: it is the newest)
		write(old, "waiting");
		write(dir.getChild("old.txt"), "outside again");
		Thread.sleep(1100);
		assertEquals("waiting", read(old));
		fs.sync();

		// (a file that is gone can't be read)
		assertTrue(dir.getChild("old.txt").delete());
		Thread.sleep(1100);
		assertThrows(IOException.class, () -> read(old));
	}

	@Test
	public void withoutRevalidateAnOutsideChangeIsNotSeen() throws Exception {
		FileSource dir = backing("local");
		CachingFileSourceFactory fs = open(dir, LONG, 1024*1024);
		assertFalse(fs.isRevalidate());
		FileSource old = fs.createFileSource("/old.txt");
		assertEquals("old", read(old));
		write(dir.getChild("old.txt"), "changed outside");
		Thread.sleep(100);
		assertEquals("old", read(old));
	}
}
