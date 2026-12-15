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
 */
package us.bringardner.parley.files.cache;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.cache.CachingFileSourceFactory.WriteMode;

/** A send that fails or stops in the middle leaves the old content of the file, never half of the new. */
public class CachingFileSourceReplaceTest {

	@TempDir
	File temp;

	private static byte [] read(FileSource f) throws IOException {
		try (InputStream in = f.getInputStream()) {
			return in.readAllBytes();
		}
	}

	private static void write(FileSource f, byte [] data) throws IOException {
		try (OutputStream out = f.getOutputStream(false)) {
			out.write(data);
		}
	}

	@Test
	public void aSendThatFailsHalfWayLeavesTheOldContent() throws Exception {
		File dir = Files.createTempDirectory(temp.toPath(), "r").toFile();
		FileSource raw = FileSource.of(dir);
		assertTrue(raw.getCapabilities().atomicReplace(), "the local file system replaces in one step");
		byte [] old = "old content".getBytes();
		write(raw.getChild("f"), old);
		FaultPlan plan = new FaultPlan(1);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(FaultyFileSource.of(raw, plan), 10, 1024, null,
				WriteMode.BEHIND, 600_000, 1024, 100_000, false, 5000);
		try {
			byte [] data = new byte[200];
			Arrays.fill(data, (byte) 'n');
			write(fs.createFileSource("/f"), data);
			plan.setFailWritesAfterBytes(50);
			assertThrows(IOException.class, fs::sync);
			assertArrayEquals(old, read(raw.getChild("f")), "the old content is still there");
			assertArrayEquals(data, read(fs.createFileSource("/f")), "the cache still has the new content");
			assertArrayEquals(new String [] {"f"}, fs.root().list(), "no hidden file is listed");
			plan.setFailWritesAfterBytes(-1);
			fs.sync();
			assertArrayEquals(data, read(raw.getChild("f")));
			assertArrayEquals(new String [] {"f"}, raw.list(), "the hidden file is gone");
		} finally {
			plan.setFailWritesAfterBytes(-1);
			fs.disConnect();
		}
	}

	@Test
	public void aHiddenFileLeftByAFailureIsDeletedWhenTheFolderWorksAgain() throws Exception {
		File dir = Files.createTempDirectory(temp.toPath(), "r").toFile();
		FileSource raw = FileSource.of(dir);
		write(raw.getChild("f"), "old".getBytes());
		FaultPlan plan = new FaultPlan(1);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(FaultyFileSource.of(raw, plan), 10, 1024, null,
				WriteMode.BEHIND, 600_000, 1024, 100_000, false, 5000);
		try {
			write(fs.createFileSource("/f"), "new".getBytes());
			// (the rename fails and so does the delete of the hidden file that follows it)
			plan.failNext("rename", 1);
			plan.failNext("delete", 1);
			assertThrows(IOException.class, fs::sync);
			assertTrue(raw.list().length > 1, "the failure left a hidden file");
			assertArrayEquals(new String [] {"f"}, fs.root().list());
			fs.sync();
			assertArrayEquals(new String [] {"f"}, raw.list());
			assertArrayEquals("new".getBytes(), read(raw.getChild("f")));
		} finally {
			fs.disConnect();
		}
	}

	@Test
	public void newFilesInOneFolderCostOneListingAndOneWriteEach() throws Exception {
		File dir = Files.createTempDirectory(temp.toPath(), "r").toFile();
		FileSource raw = FileSource.of(dir);
		FaultPlan plan = new FaultPlan(1);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(FaultyFileSource.of(raw, plan), 100, 1024, null,
				WriteMode.BEHIND, 600_000, 1<<20, 100_000, false, 5000);
		try {
			plan.resetCounts();
			for(int i = 0; i < 50; i++) {
				write(fs.createFileSource("/n"+i), new byte [] {(byte) i});
			}
			assertEquals(0, plan.count("stat"), "no file is asked about alone");
			assertEquals(1, plan.count("list"), "the folder is listed once");
			assertEquals(0, plan.count("write"), "nothing is sent yet");
			fs.sync();
			assertEquals(50, plan.count("write"), "one write for each file");
			assertEquals(0, plan.count("stat"), "a file seen not to exist is written in place without asking");
			assertEquals(50, raw.list().length);
			assertArrayEquals(new byte [] {7}, read(raw.getChild("n7")));
		} finally {
			fs.disConnect();
		}
	}

	@Test
	public void manyWritersInOneFolderDoNotListItAgainForEveryFile() throws Exception {
		File dir = Files.createTempDirectory(temp.toPath(), "r").toFile();
		FileSource raw = FileSource.of(dir);
		FaultPlan plan = new FaultPlan(1);
		CachingFileSourceFactory fs = new CachingFileSourceFactory(FaultyFileSource.of(raw, plan), 1000, 1024, null,
				WriteMode.BEHIND, 5, 1<<20, 100_000, false, 5000);
		try {
			plan.resetCounts();
			plan.setLatencyMillis(2);
			int threads = 8;
			Thread [] all = new Thread [threads];
			Throwable [] failure = new Throwable [1];
			for(int t = 0; t < threads; t++) {
				int id = t;
				all[t] = new Thread(() -> {
					try {
						for(int i = 0; i < 40; i++) {
							write(fs.createFileSource("/t"+id+"-"+i), new byte [] {(byte) i});
						}
					} catch (Throwable e) {
						failure[0] = e;
					}
				});
				all[t].start();
			}
			for(Thread th : all) {
				th.join();
			}
			assertNull(failure[0]);
			plan.setLatencyMillis(0);
			fs.sync();
			assertEquals(threads*40, raw.list().length);
			assertEquals(threads*40, fs.root().list().length);
			// (each writer may load the names once while the first loads are under way; after that they are kept)
			assertTrue(plan.count("list") <= 2*threads+2, "listings: "+plan.count("list"));
			assertTrue(plan.count("stat") <= 2*threads+2, "stat calls: "+plan.count("stat"));
		} finally {
			plan.setLatencyMillis(0);
			fs.disConnect();
		}
	}
}
