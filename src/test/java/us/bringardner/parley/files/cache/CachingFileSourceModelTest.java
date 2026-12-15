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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.cache.CachingFileSourceFactory.WriteMode;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/**
 * Random operations made through a caching file system and, directly, on a second folder of the same kind (the
 * reference). Every answer must be the same, and after a sync the folder behind the cache must be the reference's
 * folder, file for file. Some runs fail the operations on the folder behind the cache at random.
 * <p>
 * An operation that fails by injection before it starts changes nothing, so it is not made on the reference. A write
 * that fails by injection after its stream was opened leaves its file in an unknown state; that file is left alone
 * until the next sync that works, when the reference is made to match the folder behind the cache.
 * </p>
 * <p>
 * A failing run names its seed. Runs with the thread that sends in write-behind mode, and runs with random failures,
 * are not exactly repeatable, because what the thread does depends on timing. Properties: cache.model.seeds (how many
 * seeds a configuration runs, 3), cache.model.ops (operations in a run, 1200).
 * </p>
 */
public class CachingFileSourceModelTest {

	private static final String [] FOLDERS = {"/", "/a", "/b", "/a/x"};
	private static final String [] NAMES = {"f0", "f1", "f2", "f3", "f4"};
	private static final String [] MADE_FOLDERS = {"/a", "/b", "/a/x", "/c", "/c/d", "/d"};

	@TempDir
	File temp;

	static Stream<Arguments> runs() {
		int seeds = Integer.getInteger("cache.model.seeds", 3);
		List<Arguments> ret = new ArrayList<>();
		for(String kind : new String[] {"memory", "local"}) {
			for(int seed = 1; seed <= seeds; seed++) {
				//                         kind, mode,  flushMillis, failRate, seed
				ret.add(Arguments.of(kind, WriteMode.THROUGH, 1000L, 0.0, seed));
				ret.add(Arguments.of(kind, WriteMode.BEHIND, 600_000L, 0.0, seed));
				ret.add(Arguments.of(kind, WriteMode.BEHIND, 3L, 0.0, seed));
				ret.add(Arguments.of(kind, WriteMode.THROUGH, 1000L, 0.1, seed));
				ret.add(Arguments.of(kind, WriteMode.BEHIND, 3L, 0.1, seed));
			}
		}
		return ret.stream();
	}

	@ParameterizedTest(name = "{0} {1} flush={2}ms failRate={3} seed={4}")
	@MethodSource("runs")
	public void theCacheAnswersAsTheFolderItselfWould(String kind, WriteMode mode, long flushMillis, double failRate, long seed) throws Exception {
		int ops = Integer.getInteger("cache.model.ops", 1200);
		MemoryFileSourceFactory mem = null;
		FileSource rawA;
		FileSource rawB;
		if( kind.equals("memory") ) {
			mem = new MemoryFileSourceFactory();
			mem.connect(new Properties());
			rawA = mem.listRoots()[0].getChild("A");
			rawB = mem.listRoots()[0].getChild("B");
			assertTrue(rawA.mkdirs());
			assertTrue(rawB.mkdirs());
		} else {
			File run = Files.createTempDirectory(temp.toPath(), "run").toFile();
			File fa = new File(run, "A");
			File fb = new File(run, "B");
			assertTrue(fa.mkdirs());
			assertTrue(fb.mkdirs());
			rawA = FileSource.of(fa);
			rawB = FileSource.of(fb);
		}
		try {
			new Run(rawA, rawB, mode, flushMillis, failRate, seed).go(ops);
		} finally {
			if( mem != null ) {
				mem.disConnect();
			}
		}
	}

	/** what an operation did: its answer, or the error it ended with */
	private static final class Out {
		final Object value;
		final IOException error;

		Out(Object value, IOException error) {
			this.value = value;
			this.error = error;
		}

		boolean injected() {
			return error != null && FaultPlan.isInjected(error);
		}

		@Override
		public String toString() {
			return error != null ? "error "+error : value instanceof byte[] ? "bytes "+((byte[]) value).length : String.valueOf(value);
		}
	}

	private interface Call {
		Object run() throws IOException;
	}

	private static Out attempt(Call call) {
		try {
			return new Out(call.run(), null);
		} catch (IOException e) {
			return new Out(null, e);
		}
	}

	private final class Run {
		private final FileSource rawA;
		private final FileSource rawB;
		private final FaultPlan plan;
		private final CachingFileSourceFactory fs;
		private final Random rnd;
		private final String label;
		private final boolean faults;
		/** files whose state behind the cache is not known, after a write that failed once it was open */
		private final Set<String> uncertain = new HashSet<>();
		private int step;
		private String last = "";

		Run(FileSource rawA, FileSource rawB, WriteMode mode, long flushMillis, double failRate, long seed) throws IOException {
			this.rawA = rawA;
			this.rawB = rawB;
			this.rnd = new Random(seed);
			this.plan = new FaultPlan(seed);
			this.faults = failRate > 0;
			this.label = mode+" flush="+flushMillis+" failRate="+failRate+" seed="+seed;
			for(String dir : new String[] {"a", "b", "a/x"}) {
				assertTrue(rawA.getChild(dir).mkdirs());
				assertTrue(rawB.getChild(dir).mkdirs());
			}
			// (a small cache and small files, so files are unloaded and some are too large to keep)
			this.fs = new CachingFileSourceFactory(FaultyFileSource.of(rawA, plan), 4, 64, null, mode, flushMillis, 200,
					100_000, false, 5000);
			plan.setFailRate(failRate);
		}

		private String where() {
			return label+", operation "+step+" ("+last+")";
		}

		private FileSource a(String path) throws IOException {
			return path.equals("/") ? fs.root() : fs.createFileSource(path);
		}

		private FileSource b(String path) throws IOException {
			return at(rawB, path);
		}

		private FileSource at(FileSource base, String path) throws IOException {
			FileSource ret = base;
			for(String part : path.split("/")) {
				if( !part.isEmpty() ) {
					ret = ret.getChild(part);
				}
			}
			return ret;
		}

		void go(int ops) throws Exception {
			boolean ended = false;
			try {
				for(step = 1; step <= ops; step++) {
					step();
					if( step % 40 == 0 ) {
						audit();
					}
				}
				// (the folder behind the cache works again: everything that waits is sent, and the folders are the same)
				plan.setFailRate(0);
				last = "end";
				fs.sync();
				resync();
				assertEquals(0, fs.getDirtyFileCount(), where());
				assertFalse(fs.isStopped(), where());
				assertEquals(snapshot(rawB, Set.of()), snapshot(rawA, Set.of()), "behind the cache after the last sync: "+where());
				audit();
				fs.disConnect();
				ended = true;
				assertEquals(snapshot(rawB, Set.of()), snapshot(rawA, Set.of()), "after close: "+where());
				assertNoSendingThread();
			} finally {
				if( !ended ) {
					plan.setFailRate(0);
					try {
						fs.disConnect();
					} catch (IOException e) {
						// (the run already failed; this is only to end its thread)
					}
				}
			}
		}

		private void assertNoSendingThread() throws InterruptedException {
			long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
			boolean found;
			do {
				found = false;
				for(Thread t : Thread.getAllStackTraces().keySet()) {
					found |= t.isAlive() && t.getName().equals("caching-file-source-flush");
				}
				if( found ) {
					Thread.sleep(10);
				}
			} while( found && System.nanoTime() < end );
			assertFalse(found, "the thread that sends ended: "+where());
		}

		private String file() {
			for(int tries = 0; tries < 20; tries++) {
				String dir = FOLDERS[rnd.nextInt(FOLDERS.length)];
				String path = CachingFileSourceFactory.join(dir, NAMES[rnd.nextInt(NAMES.length)]);
				if( !uncertain.contains(path) ) {
					return path;
				}
			}
			return null;
		}

		private byte [] data() {
			int len = rnd.nextInt(10) == 0 ? 60+rnd.nextInt(100) : rnd.nextInt(24);
			byte [] ret = new byte[len];
			rnd.nextBytes(ret);
			return ret;
		}

		private void step() throws Exception {
			int pick = rnd.nextInt(100);
			if( pick < 22 ) {
				write(file(), data(), false);
			} else if( pick < 30 ) {
				write(file(), data(), true);
			} else if( pick < 48 ) {
				read(file());
			} else if( pick < 56 ) {
				stat(file());
			} else if( pick < 64 ) {
				list(FOLDERS[rnd.nextInt(FOLDERS.length)]);
			} else if( pick < 70 ) {
				delete(file());
			} else if( pick < 74 ) {
				deleteFolder(MADE_FOLDERS[rnd.nextInt(MADE_FOLDERS.length)]);
			} else if( pick < 79 ) {
				mkdir(MADE_FOLDERS[rnd.nextInt(MADE_FOLDERS.length)], rnd.nextBoolean());
			} else if( pick < 83 ) {
				createNewFile(file());
			} else if( pick < 90 ) {
				rename(file(), file());
			} else if( pick < 92 ) {
				renameFolder();
			} else {
				sync();
			}
		}

		/** both sides gave the same answer, or both failed */
		private void same(Out x, Out y) {
			if( x.error != null || y.error != null ) {
				assertTrue(x.error != null && y.error != null, "one failed and one did not: cache "+x+", reference "+y+" at "+where());
				return;
			}
			if( x.value instanceof byte[] ) {
				assertArrayEquals((byte[]) y.value, (byte[]) x.value, "at "+where());
			} else {
				assertEquals(y.value, x.value, "cache "+x+", reference "+y+" at "+where());
			}
		}

		private void both(String what, Call onCache, Call onReference) {
			last = what;
			Out x = attempt(onCache);
			if( x.injected() ) {
				return;
			}
			same(x, attempt(onReference));
		}

		private void write(String path, byte [] data, boolean append) throws IOException {
			if( path == null ) {
				return;
			}
			last = (append ? "append " : "write ")+path+" "+data.length+" bytes";
			FileSource f = a(path);
			Out x;
			OutputStream out = null;
			try {
				out = f.getOutputStream(append);
			} catch (IOException e) {
				x = new Out(null, e);
				if( x.injected() ) {
					return;
				}
				same(x, attempt(() -> put(b(path), data, append)));
				return;
			}
			IOException failed = null;
			try {
				out.write(data);
			} catch (IOException e) {
				failed = e;
			}
			try {
				out.close();
			} catch (IOException e) {
				failed = failed == null ? e : failed;
			}
			if( failed != null ) {
				assertTrue(FaultPlan.isInjected(failed), "a stream failed and it was not injected: "+failed+" at "+where());
				uncertain.add(path);
				return;
			}
			same(new Out("ok", null), attempt(() -> put(b(path), data, append)));
		}

		private Object put(FileSource f, byte [] data, boolean append) throws IOException {
			try (OutputStream out = f.getOutputStream(append)) {
				out.write(data);
			}
			return "ok";
		}

		private byte [] readAll(FileSource f) throws IOException {
			try (InputStream in = f.getInputStream()) {
				return in.readAllBytes();
			}
		}

		private void read(String path) throws IOException {
			if( path != null ) {
				both("read "+path, () -> readAll(a(path)), () -> readAll(b(path)));
			}
		}

		private List<Object> statOf(FileSource f) throws IOException {
			boolean file = f.isFile();
			return Arrays.asList(f.exists(), file, f.isDirectory(), file ? f.length() : -1L);
		}

		private void stat(String path) throws IOException {
			if( path != null ) {
				both("stat "+path, () -> statOf(a(path)), () -> statOf(b(path)));
			}
		}

		private List<String> namesIn(FileSource dir, String path) throws IOException {
			List<String> ret = new ArrayList<>(Arrays.asList(dir.list()));
			ret.removeIf(name -> uncertain.contains(CachingFileSourceFactory.join(path, name)));
			ret.sort(null);
			return ret;
		}

		private void list(String path) throws IOException {
			if( b(path).isDirectory() ) {
				both("list "+path, () -> namesIn(a(path), path), () -> namesIn(b(path), path));
			}
		}

		private void delete(String path) throws IOException {
			if( path != null ) {
				both("delete "+path, () -> a(path).delete(), () -> b(path).delete());
			}
		}

		private void deleteFolder(String path) throws IOException {
			if( uncertain.isEmpty() ) {
				both("delete folder "+path, () -> a(path).delete(), () -> b(path).delete());
			}
		}

		private void mkdir(String path, boolean all) throws IOException {
			both((all ? "mkdirs " : "mkdir ")+path, () -> all ? a(path).mkdirs() : a(path).mkdir(),
					() -> all ? b(path).mkdirs() : b(path).mkdir());
		}

		private void createNewFile(String path) throws IOException {
			if( path != null ) {
				both("createNewFile "+path, () -> a(path).createNewFile(), () -> b(path).createNewFile());
			}
		}

		private void rename(String from, String to) throws IOException {
			// (a name that is taken is left out: what a rename onto a file does differs between file systems)
			if( from != null && to != null && !from.equals(to) && !b(to).exists() && !b(from).isDirectory() ) {
				both("rename "+from+" to "+to, () -> a(from).renameTo(a(to)), () -> b(from).renameTo(b(to)));
			}
		}

		private void renameFolder() throws IOException {
			if( !uncertain.isEmpty() ) {
				return;
			}
			String from = rnd.nextBoolean() ? "/c" : "/d";
			String to = from.equals("/c") ? "/d" : "/c";
			if( b(from).isDirectory() && !b(to).exists() ) {
				both("rename folder "+from+" to "+to, () -> a(from).renameTo(a(to)), () -> b(from).renameTo(b(to)));
			}
		}

		private void sync() throws Exception {
			last = "sync";
			Out x = attempt(() -> {
				fs.sync();
				return "ok";
			});
			if( x.injected() ) {
				return;
			}
			assertNull(x.error, "sync failed and it was not injected at "+where());
			resync();
			assertEquals(snapshot(rawB, Set.of()), snapshot(rawA, Set.of()), "behind the cache after a sync: "+where());
		}

		/** the reference takes the state the folder behind the cache has for the files a failed write left unknown */
		private void resync() throws IOException {
			for(String path : uncertain) {
				FileSource real = at(rawA, path);
				FileSource ref = b(path);
				if( real.exists() ) {
					try (OutputStream out = ref.getOutputStream(false)) {
						out.write(readAll(real));
					}
				} else if( ref.exists() ) {
					assertTrue(ref.delete());
				}
			}
			uncertain.clear();
		}

		/** everything seen through the cache is what the reference has (nothing fails while this looks) */
		private void audit() throws IOException {
			boolean was = faults;
			plan.setSuspended(true);
			try {
				last = "audit";
				assertEquals(snapshot(rawB, uncertain), snapshot(fs.root(), uncertain), "through the cache: "+where());
			} finally {
				plan.setSuspended(false);
				assert was == faults;
			}
		}
	}

	/** every folder and file below base, as path to "dir" or the content in hex; paths in skip are left out */
	private static Map<String, String> snapshot(FileSource base, Set<String> skip) throws IOException {
		Map<String, String> ret = new TreeMap<>();
		walk(base, "", skip, ret);
		return ret;
	}

	private static void walk(FileSource dir, String path, Set<String> skip, Map<String, String> into) throws IOException {
		String [] names = dir.list();
		Arrays.sort(names);
		for(String name : names) {
			String p = path+"/"+name;
			if( skip.contains(p) ) {
				continue;
			}
			FileSource f = dir.getChild(name);
			if( f.isDirectory() ) {
				into.put(p, "dir");
				walk(f, p, skip, into);
			} else {
				StringBuilder hex = new StringBuilder();
				try (InputStream in = f.getInputStream()) {
					for(byte x : in.readAllBytes()) {
						hex.append(String.format("%02x", x));
					}
				}
				into.put(p, hex.toString());
			}
		}
	}
}
