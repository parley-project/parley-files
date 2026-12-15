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
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/** The fault-injecting file system does what the real one does until the plan says otherwise. */
public class FaultyFileSourceTest {

	@TempDir
	File temp;

	private MemoryFileSourceFactory mem;

	@AfterEach
	public void tearDown() throws IOException {
		if( mem != null ) {
			mem.disConnect();
		}
	}

	private FileSource base(String kind) throws IOException {
		if( kind.equals("memory") ) {
			mem = new MemoryFileSourceFactory();
			mem.connect(new Properties());
			FileSource dir = mem.listRoots()[0].getChild("data");
			assertTrue(dir.mkdirs());
			return dir;
		}
		File f = new File(temp, "data");
		assertTrue(f.mkdirs());
		return FileSource.of(f);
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

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void itIsTheRealFolderUntilThePlanSaysOtherwise(String kind) throws IOException {
		FileSource real = base(kind);
		FaultPlan plan = new FaultPlan();
		FileSource faulty = FaultyFileSource.of(real, plan);

		assertTrue(faulty.getChild("sub").mkdir());
		write(faulty.getChild("sub").getChild("a.txt"), "aaa");
		assertEquals("aaa", read(real.getChild("sub").getChild("a.txt")));
		assertEquals("aaa", read(faulty.getChild("sub/a.txt")));
		assertEquals(Arrays.asList("a.txt"), Arrays.asList(faulty.getChild("sub").list()));
		assertEquals("/sub/a.txt", faulty.getChild("sub").getChild("a.txt").getAbsolutePath());
		assertEquals("/sub", faulty.getChild("sub").getChild("a.txt").getParentFile().getAbsolutePath());
		assertTrue(faulty.getChild("sub").getChild("a.txt").renameTo(faulty.getChild("sub").getChild("b.txt")));
		assertEquals("aaa", read(real.getChild("sub").getChild("b.txt")));
		assertTrue(faulty.getChild("sub").getChild("b.txt").delete());
		assertFalse(real.getChild("sub").getChild("b.txt").exists());
		assertTrue(plan.total() > 0);
		assertEquals(0, plan.count("nothing"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void thePlanFailsTheNextOperationsOfAKindAndCountsThem(String kind) throws IOException {
		FileSource real = base(kind);
		write(real.getChild("a.txt"), "aaa");
		FaultPlan plan = new FaultPlan().failNext("read", 2);
		FileSource a = FaultyFileSource.of(real, plan).getChild("a.txt");

		IOException first = assertThrows(IOException.class, () -> read(a));
		assertTrue(FaultPlan.isInjected(first));
		assertThrows(IOException.class, () -> read(a));
		assertEquals("aaa", read(a));
		assertEquals(3, plan.count("read"));
		assertEquals(0, plan.count("write"));

		// (other kinds were not touched)
		write(a, "bbb");
		assertEquals(1, plan.count("write"));
		plan.resetCounts();
		assertEquals(0, plan.total());
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void everythingFailsWhileFailAllIsOnAndNothingWhenSuspended(String kind) throws IOException {
		FileSource real = base(kind);
		FaultPlan plan = new FaultPlan().setFailAll(true);
		FileSource faulty = FaultyFileSource.of(real, plan);
		FileSource a = faulty.getChild("a.txt");

		assertThrows(IOException.class, () -> write(a, "x"));
		assertThrows(IOException.class, a::exists);
		assertThrows(IOException.class, faulty::list);
		assertThrows(IOException.class, a::createNewFile);
		assertThrows(IOException.class, faulty.getChild("d")::mkdir);
		assertFalse(real.getChild("a.txt").exists(), "a failed operation changes nothing");

		plan.setSuspended(true);
		write(a, "x");
		assertEquals("x", read(a));
		plan.setSuspended(false);
		assertThrows(IOException.class, () -> read(a));
		plan.setFailAll(false);
		assertEquals("x", read(a));
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void randomFailuresFollowTheSeedAndTheRate(String kind) throws IOException {
		FileSource real = base(kind);
		write(real.getChild("a.txt"), "aaa");

		FaultPlan never = new FaultPlan(1).setFailRate(0);
		FaultPlan always = new FaultPlan(1).setFailRate(1);
		for(int idx = 0; idx < 50; idx++) {
			assertEquals("aaa", read(FaultyFileSource.of(real, never).getChild("a.txt")));
			assertThrows(IOException.class, () -> read(FaultyFileSource.of(real, always).getChild("a.txt")));
		}

		// (the same seed fails the same operations)
		boolean [] one = failures(real, 42);
		boolean [] two = failures(real, 42);
		assertArrayEquals(one, two);
		int failed = 0;
		for(boolean f : one) {
			failed += f ? 1 : 0;
		}
		assertTrue(failed > 10 && failed < 90, "about a third of 100 fail: "+failed);
	}

	private static boolean [] failures(FileSource real, long seed) throws IOException {
		FileSource a = FaultyFileSource.of(real, new FaultPlan(seed).setFailRate(0.3)).getChild("a.txt");
		boolean [] ret = new boolean[100];
		for(int idx = 0; idx < ret.length; idx++) {
			try {
				read(a);
			} catch (IOException e) {
				ret[idx] = FaultPlan.isInjected(e);
			}
		}
		return ret;
	}

	@ParameterizedTest
	@ValueSource(strings = {"memory", "local"})
	public void aStreamCanFailAfterSomeBytesAndLatencyIsAdded(String kind) throws IOException {
		FileSource real = base(kind);
		FaultPlan plan = new FaultPlan().setFailWritesAfterBytes(3);
		FileSource a = FaultyFileSource.of(real, plan).getChild("a.txt");
		try (OutputStream out = a.getOutputStream()) {
			out.write("abc".getBytes(StandardCharsets.UTF_8));
			IOException e = assertThrows(IOException.class, () -> out.write('d'));
			assertTrue(FaultPlan.isInjected(e));
		}
		assertEquals("abc", read(real.getChild("a.txt")), "what was written before the failure is there");

		plan.setFailWritesAfterBytes(-1).setLatencyMillis(30);
		long start = System.nanoTime();
		read(a);
		read(a);
		assertTrue(System.nanoTime()-start >= 55_000_000L, "two reads took at least two latencies");
	}
}
