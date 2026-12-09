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
package us.bringardner.parley.files.tree;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.IRandomAccessStream;

/** A folder as a file system of its own: what can't be reached, and the read only and size options. */
public class ConfinedFileSourceTest {

	@TempDir
	File temp;

	private File folder() throws IOException {
		File dir = new File(temp, "home");
		assertTrue(dir.mkdirs());
		Files.write(new File(dir, "a.txt").toPath(), "hello".getBytes(StandardCharsets.UTF_8));
		Files.createDirectories(new File(dir, "sub").toPath());
		Files.write(new File(dir, "sub/b.txt").toPath(), "bee".getBytes(StandardCharsets.UTF_8));
		Files.write(new File(temp, "secret.txt").toPath(), "secret".getBytes(StandardCharsets.UTF_8));
		return dir;
	}

	private ConfinedFileSourceFactory open(File dir, long quota, boolean readOnly) throws IOException {
		return new ConfinedFileSourceFactory(FileSource.of(dir), quota, readOnly);
	}

	private static String read(FileSource f) throws IOException {
		try (InputStream in = f.getInputStream()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static void write(FileSource f, String text) throws IOException {
		try (OutputStream out = f.getOutputStream()) {
			out.write(text.getBytes(StandardCharsets.UTF_8));
		}
	}

	private static List<String> names(FileSource dir) throws IOException {
		List<String> ret = new ArrayList<>();
		for(FileSource f : dir.listFiles()) {
			ret.add(f.getName());
		}
		ret.sort(null);
		return ret;
	}

	@Test
	public void theFolderIsTheTop() throws Exception {
		ConfinedFileSourceFactory fs = open(folder(), 0, false);
		FileSource root = fs.createFileSource("/");
		assertEquals("/", root.getAbsolutePath());
		assertNull(root.getParentFile());
		assertEquals(List.of("a.txt", "sub"), names(root));
		FileSource b = fs.createFileSource("/sub/b.txt");
		assertEquals("/sub/b.txt", b.getAbsolutePath());
		assertEquals("/sub/b.txt", b.getCanonicalPath());
		assertEquals("bee", read(b));
		assertEquals("/sub", b.getParentFile().getAbsolutePath());
		assertEquals("hello", read(root.getChild("a.txt")));
	}

	@Test
	public void dotDotNeverGoesAboveTheTop() throws Exception {
		ConfinedFileSourceFactory fs = open(folder(), 0, false);
		FileSource f = fs.createFileSource("/sub/../../../secret.txt");
		assertEquals("/secret.txt", f.getAbsolutePath());
		assertFalse(f.exists(), "the file beside the folder is not there");
		assertEquals("/", fs.createFileSource("/..").getAbsolutePath());
	}

	@Test
	public void aLinkOutsideIsRefusedAndLeftOutOfListings() throws Exception {
		File dir = folder();
		Files.createSymbolicLink(new File(dir, "out").toPath(), new File(temp, "secret.txt").toPath());
		Files.createSymbolicLink(new File(dir, "outdir").toPath(), temp.toPath());
		Files.createSymbolicLink(new File(dir, "in").toPath(), new File(dir, "a.txt").toPath());
		ConfinedFileSourceFactory fs = open(dir, 0, false);
		assertThrows(IOException.class, () -> fs.createFileSource("/out"));
		assertThrows(IOException.class, () -> fs.createFileSource("/outdir/secret.txt"));
		assertEquals(List.of("a.txt", "in", "sub"), names(fs.createFileSource("/")));
		assertEquals("hello", read(fs.createFileSource("/in")));
		assertEquals("/a.txt", fs.createFileSource("/in").getLinkedTo().getAbsolutePath());
	}

	@Test
	public void symbolicLinksCantBeMade() throws Exception {
		ConfinedFileSourceFactory fs = open(folder(), 0, false);
		FileSource link = fs.createFileSource("/ln");
		assertThrows(IOException.class, () -> fs.createSymbolicLink(link, fs.createFileSource("/a.txt")));
		assertThrows(IOException.class, () -> fs.createSymbolicLink(link, "../secret.txt"));
	}

	@Test
	public void filesCanBeMadeChangedMovedAndDeleted() throws Exception {
		File dir = folder();
		ConfinedFileSourceFactory fs = open(dir, 0, false);
		FileSource n = fs.createFileSource("/new/deep/n.txt");
		assertTrue(n.getParentFile().mkdirs());
		write(n, "made");
		assertEquals("made", new String(Files.readAllBytes(new File(dir, "new/deep/n.txt").toPath()), StandardCharsets.UTF_8));
		FileSource moved = fs.createFileSource("/moved.txt");
		assertTrue(n.renameTo(moved));
		assertEquals("made", read(moved));
		assertTrue(moved.delete());
		assertFalse(new File(dir, "moved.txt").exists());
		// (not out of the folder, and not the top)
		assertThrows(IOException.class, () -> fs.createFileSource("/").delete());
		FileSource other = new ConfinedFileSourceFactory(FileSource.of(folder2()), 0, false).createFileSource("/x");
		assertThrows(IOException.class, () -> fs.createFileSource("/a.txt").renameTo(other));
	}

	private File folder2() throws IOException {
		File dir = new File(temp, "other");
		Files.createDirectories(dir.toPath());
		return dir;
	}

	@Test
	public void aReadOnlyFolderChangesNothing() throws Exception {
		File dir = folder();
		ConfinedFileSourceFactory fs = open(dir, 0, true);
		FileSource a = fs.createFileSource("/a.txt");
		assertEquals("hello", read(a));
		assertThrows(IOException.class, () -> a.getOutputStream());
		assertThrows(IOException.class, () -> a.getOutputStream(true));
		assertThrows(IOException.class, () -> a.getRandomAccessStream("rw"));
		assertThrows(IOException.class, () -> a.delete());
		assertThrows(IOException.class, () -> a.renameTo(fs.createFileSource("/z.txt")));
		assertThrows(IOException.class, () -> fs.createFileSource("/d").mkdir());
		assertThrows(IOException.class, () -> fs.createFileSource("/d/e").mkdirs());
		assertThrows(IOException.class, () -> fs.createFileSource("/n.txt").createNewFile());
		assertThrows(IOException.class, () -> a.setLastModifiedTime(1000));
		try (IRandomAccessStream in = a.getRandomAccessStream("r")) {
			assertEquals('h', in.read());
		}
		assertEquals("hello", new String(Files.readAllBytes(new File(dir, "a.txt").toPath()), StandardCharsets.UTF_8));
		assertFalse(new File(dir, "d").exists());
	}

	@Test
	public void theSizeLimitStopsWritesThatWouldGoOverIt() throws Exception {
		// (a.txt 5 + b.txt 3 = 8 bytes are there)
		ConfinedFileSourceFactory fs = open(folder(), 20, false);
		assertEquals(8, fs.usedBytes());
		FileSource f = fs.createFileSource("/f.txt");
		write(f, "0123456789");
		assertEquals("0123456789", read(f));
		FileSource g = fs.createFileSource("/g.txt");
		IOException e = assertThrows(IOException.class, () -> write(g, "0123456789"));
		assertTrue(e.getMessage().contains("size limit"), e.getMessage());
		// (a file that is replaced is not counted twice)
		write(f, "abcdefghij");
		assertEquals("abcdefghij", read(f));
		// (appending counts)
		assertThrows(IOException.class, () -> {
			try (OutputStream out = f.getOutputStream(true)) {
				out.write(new byte[12]);
			}
		});
	}

	@Test
	public void theSizeLimitAppliesToRandomAccessWrites() throws Exception {
		ConfinedFileSourceFactory fs = open(folder(), 12, false);
		FileSource f = fs.createFileSource("/r.bin");
		try (IRandomAccessStream out = f.getRandomAccessStream("rw")) {
			out.write(new byte[4]);
			assertThrows(IOException.class, () -> out.write(new byte[8]));
		}
		try (IRandomAccessStream out = f.getRandomAccessStream("rw")) {
			assertThrows(IOException.class, () -> out.setLength(100));
		}
	}

	@Test
	public void theTempDirectoryIsInsideTheFolder() throws Exception {
		File dir = folder();
		ConfinedFileSourceFactory fs = open(dir, 0, false);
		FileSource tmp = fs.getTempDirectory();
		assertEquals("/tmp", tmp.getAbsolutePath());
		assertTrue(new File(dir, "tmp").isDirectory());
	}

	@Test
	public void theCurrentFolderStaysInside() throws Exception {
		ConfinedFileSourceFactory fs = open(folder(), 0, false);
		fs.setCurrentDirectory(fs.createFileSource("/sub"));
		assertEquals("bee", read(fs.createFileSource("b.txt")));
		assertEquals("/a.txt", fs.createFileSource("../a.txt").getAbsolutePath());
		assertThrows(IOException.class, () -> fs.setCurrentDirectory(FileSource.of(temp)));
	}

	@Test
	public void itNeedsAFolder() throws Exception {
		assertThrows(IOException.class, () -> new ConfinedFileSourceFactory(FileSource.of(new File(folder(), "a.txt"))));
	}

	@Test
	public void theTitleIsWhatABrowserShows() throws Exception {
		File dir = folder();
		assertEquals("folder", new ConfinedFileSourceFactory(FileSource.of(dir)).getTitle());
		assertEquals("folder:home", new ConfinedFileSourceFactory(FileSource.of(dir), 0, false, "home").getTitle());
		assertEquals("folder", new ConfinedFileSourceFactory(FileSource.of(dir), 0, false, " ").getTitle());
	}

	@Test
	public void noMethodShowsTheRealPathOrGivesAFileOutsideTheFolder() throws Exception {
		File dir = folder();
		String real = dir.getCanonicalPath();
		FileSource top = open(dir, 0, false).root();
		for(FileSource f : new FileSource[] {top, top.getChild("a.txt"), top.getChild("sub").getChild("b.txt"), top.getChild("sub").getChild("missing")}) {
			String where = f.getAbsolutePath();
			assertFalse(where.contains(real), where);
			assertEquals(where, f.getCanonicalPath());
			assertEquals(where, f.getPath());
			assertFalse(f.toString().contains(real), f.toString());

			// the canonical file is the same file in the folder, still confined
			FileSource canonical = f.getCanonicalFile();
			assertTrue(canonical instanceof ConfinedFileSource, canonical.getClass().getName());
			assertEquals(where, canonical.getAbsolutePath());
			assertEquals(f.exists(), canonical.exists());
			if( !where.equals("/") ) {
				assertEquals(f.getParentFile().getAbsolutePath(), canonical.getParentFile().getAbsolutePath());
			}
			assertNull(top.getParentFile());
			assertEquals("/", canonical.getAbsoluteFile().getFileSourceFactory().createFileSource("/..").getAbsolutePath());

			// a path and a URI over it are the folder's, and a URL can't be made
			java.nio.file.Path path = f.toPath();
			assertFalse(path.toString().contains(real), path.toString());
			assertEquals(where, path.toString());
			assertFalse(f.toURI().toString().contains(real), f.toURI().toString());
			assertThrows(java.net.MalformedURLException.class, f::toURL);
		}
		// it can be read through its path, and a path over the top has no way out
		assertEquals("hello", new String(Files.readAllBytes(top.getChild("a.txt").toPath()), StandardCharsets.UTF_8));
		assertFalse(Files.exists(top.getChild("sub").toPath().resolve("../../secret.txt")));
		assertEquals("/", top.getChild("sub").getCanonicalFile().getParentFile().getAbsolutePath());
	}
}
