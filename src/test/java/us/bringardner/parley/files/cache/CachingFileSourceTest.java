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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/**
 * The read cache of {@link CachingFileSourceFactory}, over the memory file system and the local one. A change made
 * straight to the backing folder, behind the cache's back, is how a test tells what is served from memory.
 */
public class CachingFileSourceTest {

	@TempDir
	File temp;

	private MemoryFileSourceFactory mem;
	private final List<CachingFileSourceFactory> opened = new ArrayList<>();

	@AfterEach
	public void tearDown() throws IOException {
		for(CachingFileSourceFactory f : opened) {
			f.disConnect();
		}
		if( mem != null ) {
			mem.disConnect();
		}
	}

	/** these tests are about what is read, and look at the backing folder at once, so they write through */
	private CachingFileSourceFactory open(FileSource dir, int files, long bytes, String label) throws IOException {
		CachingFileSourceFactory ret = new CachingFileSourceFactory(dir, files, bytes, label,
				CachingFileSourceFactory.WriteMode.THROUGH, 1000, 1024*1024);
		opened.add(ret);
		return ret;
	}

	/** a backing folder holding a.txt ("aaa"), b.txt ("bb") and sub/c.txt ("c") */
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
		write(dir.getChild("a.txt"), "aaa");
		write(dir.getChild("b.txt"), "bb");
		assertTrue(dir.getChild("sub").mkdir());
		write(dir.getChild("sub").getChild("c.txt"), "c");
		return dir;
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
	public void readsComeFromMemoryTheSecondTime(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");

		assertEquals("aaa", read(a));
		assertEquals(0, fs.contentStats().hits());
		assertEquals("aaa", read(a));
		assertEquals(1, fs.contentStats().hits());

		// (changed behind the cache's back: the cache is the only writer, so the old content is what it serves)
		write(dir.getChild("a.txt"), "changed outside");
		assertEquals("aaa", read(a));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aWriteGoesThroughAndIsSeenAtOnce(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("aaa", read(a));

		write(a, "new content");
		assertEquals("new content", read(dir.getChild("a.txt")), "it is in the backing folder when the call returns");
		assertEquals("new content", read(a));

		try (OutputStream out = a.getOutputStream(true)) {
			out.write("!".getBytes(StandardCharsets.UTF_8));
		}
		assertEquals("new content!", read(a));
		assertEquals("new content!", read(dir.getChild("a.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aStreamOpenDuringAChangeKeepsWhatItWasOpenedWith(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		try (InputStream in = a.getInputStream()) {
			write(a, "zzzz");
			assertEquals("aaa", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		assertEquals("zzzz", read(a));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void readingFromAPosition(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("aaa", read(a));
		try (InputStream in = a.getInputStream(1)) {
			assertEquals("aa", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		assertEquals(1, fs.contentStats().hits(), "the position read came from memory");
		try (InputStream in = a.getInputStream(3)) {
			assertEquals(0, in.readAllBytes().length);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void listingsAreKeptAndChangesAreSeen(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource top = fs.createFileSource("/");

		assertEquals(Arrays.asList("a.txt", "b.txt", "sub"), names(top));
		assertEquals(0, fs.listingStats().hits());
		assertEquals(Arrays.asList("a.txt", "b.txt", "sub"), names(top));
		assertEquals(1, fs.listingStats().hits());

		// (a file added behind the cache's back is not seen)
		write(dir.getChild("hidden.txt"), "h");
		assertEquals(Arrays.asList("a.txt", "b.txt", "sub"), names(top));

		// (a change made through the cache is)
		assertTrue(fs.createFileSource("/new.txt").createNewFile());
		assertEquals(Arrays.asList("a.txt", "b.txt", "hidden.txt", "new.txt", "sub"), names(top));
		assertTrue(fs.createFileSource("/new.txt").delete());
		assertEquals(Arrays.asList("a.txt", "b.txt", "hidden.txt", "sub"), names(top));
		assertTrue(fs.createFileSource("/made").mkdir());
		assertTrue(names(top).contains("made"));

		// (the files listed are files of the cache, so what is read through them is kept)
		FileSource listed = null;
		for(FileSource f : top.listFiles()) {
			if( f.getName().equals("b.txt") ) {
				listed = f;
			}
		}
		assertNotNull(listed);
		assertEquals("/b.txt", listed.getAbsolutePath());
		assertEquals("bb", read(listed));
		assertEquals("bb", read(listed));
		assertTrue(fs.contentStats().hits() >= 1);
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void mkdirsSeesEveryFolderItMade(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource top = fs.createFileSource("/");
		FileSource sub = fs.createFileSource("/sub");
		assertEquals(Arrays.asList("c.txt"), names(sub));
		assertEquals(3, names(top).size());

		assertTrue(fs.createFileSource("/sub/x/y").mkdirs());
		assertEquals(Arrays.asList("c.txt", "x"), names(sub));
		assertEquals(Arrays.asList("y"), names(fs.createFileSource("/sub/x")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void renamingAFileAndAFolder(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource top = fs.createFileSource("/");
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("aaa", read(a));
		assertEquals(Arrays.asList("a.txt", "b.txt", "sub"), names(top));

		assertTrue(a.renameTo(fs.createFileSource("/a2.txt")));
		assertEquals(Arrays.asList("a2.txt", "b.txt", "sub"), names(top));
		assertEquals("aaa", read(fs.createFileSource("/a2.txt")));
		assertThrows(IOException.class, () -> read(fs.createFileSource("/a.txt")), "the old name is gone");

		// (a file in a folder, read so it is kept, then the folder is moved)
		assertEquals("c", read(fs.createFileSource("/sub/c.txt")));
		assertTrue(fs.createFileSource("/sub").renameTo(fs.createFileSource("/moved")));
		assertEquals(Arrays.asList("a2.txt", "b.txt", "moved"), names(top));
		assertEquals("c", read(fs.createFileSource("/moved/c.txt")));
		assertThrows(IOException.class, () -> read(fs.createFileSource("/sub/c.txt")), "what was kept under the old name is forgotten");
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aRenameMayNotLeaveTheFileSystem(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		assertThrows(IOException.class, () -> a.renameTo(dir.getChild("elsewhere.txt")));
		assertEquals("aaa", read(dir.getChild("a.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileThatIsGoneCanNotBeReadAndNothingIsKept(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("aaa", read(a));
		assertTrue(a.delete());
		assertThrows(IOException.class, () -> read(a));
		assertThrows(IOException.class, () -> read(fs.createFileSource("/never.txt")));
		assertThrows(IOException.class, () -> read(fs.createFileSource("/never.txt")));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aFileThatIsTooLargeIsReadFromTheBackingFolderEachTime(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 10, 4, null);
		FileSource big = fs.createFileSource("/big.txt");
		write(big, "12345");
		assertEquals("12345", read(big));
		assertEquals("12345", read(big));

		// (it is not kept, so a change behind the cache's back is seen)
		write(dir.getChild("big.txt"), "54321");
		assertEquals("54321", read(big));

		// (a file of exactly the largest size is kept)
		FileSource fits = fs.createFileSource("/fits.txt");
		write(fits, "1234");
		assertEquals("1234", read(fits));
		write(dir.getChild("fits.txt"), "4321");
		assertEquals("1234", read(fits));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void theLeastRecentlyUsedFileIsUnloadedWhenFull(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 2, 1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		FileSource b = fs.createFileSource("/b.txt");
		FileSource c = fs.createFileSource("/sub/c.txt");

		assertEquals("aaa", read(a));
		assertEquals("bb", read(b));
		assertEquals("aaa", read(a));
		assertEquals("c", read(c));
		assertEquals(1, fs.contentStats().evictions());

		// (b was the least recently used, so it is read again; a and c are still kept)
		write(dir.getChild("b.txt"), "BB");
		write(dir.getChild("a.txt"), "AAA");
		assertEquals("BB", read(b));
		assertEquals("AAA", read(a), "reading b unloaded a: it was the next least recently used");
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void writingThroughARandomAccessStreamForgetsTheFile(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("aaa", read(a));

		try (IRandomAccessStream stream = a.getRandomAccessStream("rw")) {
			stream.seek(1);
			stream.write('X');
		}
		assertEquals("aXa", read(a));
		assertEquals("aXa", read(dir.getChild("a.txt")));

		// (a stream for reading changes nothing)
		long hits = fs.contentStats().hits();
		try (IRandomAccessStream stream = a.getRandomAccessStream("r")) {
			assertEquals('a', stream.read());
		}
		assertEquals("aXa", read(a));
		assertEquals(hits+1, fs.contentStats().hits());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void theFileSystemKeepsToItsFolder(String kind) throws IOException {
		FileSource dir = backing(kind);
		CachingFileSourceFactory fs = open(dir, 5, 1024, "test");
		assertEquals("cache:test", fs.getTitle());
		assertEquals("cache", fs.getTypeId());
		assertSame(fs, fs.createFileSource("/a.txt").getFileSourceFactory());
		assertEquals("/", fs.root().getAbsolutePath());
		assertEquals("/sub/c.txt", fs.createFileSource("/sub/c.txt").getCanonicalPath());
		assertEquals("/sub", fs.createFileSource("/sub/c.txt").getParentFile().getAbsolutePath());
		assertEquals("5", fs.getConnectProperties().getProperty(CachingFileSourceFactory.PROPERTY_MAX_CACHED_FILES));
		assertEquals("1024", fs.getConnectProperties().getProperty(CachingFileSourceFactory.PROPERTY_MAX_FILE_BYTES));
		assertThrows(java.net.MalformedURLException.class, () -> fs.createFileSource("/a.txt").toURL());

		// (a relative path is under the current folder)
		fs.setCurrentDirectory(fs.createFileSource("/sub"));
		assertEquals("c", read(fs.createFileSource("c.txt")));
		assertThrows(IOException.class, () -> fs.setCurrentDirectory(dir));
	}

	@Test
	public void theBackingFolderAndTheSettingsAreChecked() throws IOException {
		File file = new File(temp, "plain.txt");
		assertTrue(file.createNewFile());
		assertThrows(IOException.class, () -> new CachingFileSourceFactory(FileSource.of(file)));
		FileSource dir = FileSource.of(temp);
		assertThrows(IllegalArgumentException.class, () -> new CachingFileSourceFactory(dir, 0, 10));
		assertThrows(IllegalArgumentException.class, () -> new CachingFileSourceFactory(dir, 10, 0));
		assertThrows(IllegalArgumentException.class, () -> new CachingFileSourceFactory(dir, 10, 10, null, null, 1, 1));
		assertThrows(IllegalArgumentException.class, () -> new CachingFileSourceFactory(dir, 10, 10, null, CachingFileSourceFactory.WriteMode.BEHIND, 0, 1));
		assertThrows(IllegalArgumentException.class, () -> new CachingFileSourceFactory(dir, 10, 10, null, CachingFileSourceFactory.WriteMode.BEHIND, 1, 0));
		CachingFileSourceFactory fs = new CachingFileSourceFactory(dir);
		assertEquals(CachingFileSourceFactory.DEFAULT_MAX_CACHED_FILES, fs.getMaxCachedFiles());
		assertEquals(CachingFileSourceFactory.DEFAULT_MAX_FILE_BYTES, fs.getMaxFileBytes());
		assertEquals(CachingFileSourceFactory.WriteMode.BEHIND, fs.getWriteMode());
		assertEquals(1000, fs.getFlushIntervalMillis());
		assertEquals(64L*1024*1024, fs.getMaxDirtyBytes());
		fs.disConnect();
	}

	@Test
	public void symbolicLinksAreMadeAtFilesOfTheFileSystem() throws IOException {
		FileSource dir = backing("local");
		CachingFileSourceFactory fs = open(dir, 1000, 4L*1024*1024, null);
		FileSource top = fs.createFileSource("/");
		assertEquals(3, names(top).size());
		FileSource link = fs.createFileSource("/link.txt");
		try {
			fs.createSymbolicLink(link, fs.createFileSource("/a.txt"));
		} catch (IOException e) {
			org.junit.jupiter.api.Assumptions.assumeTrue(false, "this file system can't make a symbolic link: "+e);
		}
		assertTrue(names(top).contains("link.txt"), "the new link is in the listing");
		assertEquals("aaa", read(link));
		assertEquals("/a.txt", link.getLinkedTo().getAbsolutePath());
		assertThrows(IOException.class, () -> fs.createSymbolicLink(dir.getChild("other"), fs.createFileSource("/a.txt")));
	}
}
