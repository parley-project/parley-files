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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.cache.CachingFileSourceFactory.WriteMode;

/**
 * Times the caching file system against the folder behind it, over a folder that takes a set time for every
 * operation. It is not a test (its name does not end in Test); run its main method. Arguments: the delay in
 * milliseconds for every operation behind the cache (default 1) and a scale for the number of operations (default 1).
 * <p>
 * Each workload runs on three file systems: the folder itself (direct), the cache in write-through mode, and the cache
 * in write-behind mode with a flush interval of 1 second. The time includes a sync() at the end of the workload, so
 * write-behind is not credited for work it has not done. "behind" is how many operations reached the folder.
 * </p>
 */
public class CachingFileSourcePerf {

	private static final String [] MODES = {"direct", "through", "behind"};
	private static long delay = 1;
	private static int scale = 1;
	private static File root;

	private static final class Env implements AutoCloseable {
		final FaultPlan plan = new FaultPlan(1);
		final FileSource fs;
		final CachingFileSourceFactory cache;

		Env(String mode, int cached, long maxFile) throws IOException {
			File dir = Files.createTempDirectory(root.toPath(), "w").toFile();
			FileSource faulty = FaultyFileSource.of(FileSource.of(dir), plan);
			if( mode.equals("direct") ) {
				cache = null;
				fs = faulty;
			} else {
				cache = new CachingFileSourceFactory(faulty, cached, maxFile, null,
						mode.equals("through") ? WriteMode.THROUGH : WriteMode.BEHIND, 1000, 64L<<20);
				fs = cache.root();
			}
		}

		void sync() throws IOException {
			if( cache != null ) {
				cache.sync();
			}
		}

		@Override
		public void close() throws IOException {
			if( cache != null ) {
				cache.disConnect();
			}
		}
	}

	private interface Workload {
		void run(FileSource fs, int threadId) throws Exception;
	}

	private static byte [] bytes(Random rnd, int n) {
		byte [] ret = new byte[n];
		rnd.nextBytes(ret);
		return ret;
	}

	private static void put(FileSource f, byte [] data) throws IOException {
		try (OutputStream out = f.getOutputStream(false)) {
			out.write(data);
		}
	}

	private static int get(FileSource f) throws IOException {
		try (InputStream in = f.getInputStream()) {
			return in.readAllBytes().length;
		}
	}

	private static void report(String name, int threads, int cached, long maxFile, Workload prepare, Workload work) throws Exception {
		StringBuilder line = new StringBuilder(String.format("%-34s", name));
		long directMillis = 0;
		for(String mode : MODES) {
			try (Env env = new Env(mode, cached, maxFile)) {
				if( prepare != null ) {
					env.plan.setLatencyMillis(0);
					prepare.run(env.fs, 0);
					env.sync();
				}
				env.plan.resetCounts();
				env.plan.setLatencyMillis(delay);
				long start = System.nanoTime();
				List<Thread> workers = new ArrayList<>();
				AtomicLong failed = new AtomicLong();
				for(int t = 0; t < threads; t++) {
					int id = t;
					Thread th = new Thread(() -> {
						try {
							work.run(env.fs, id);
						} catch (Exception e) {
							failed.incrementAndGet();
							e.printStackTrace();
						}
					});
					workers.add(th);
					th.start();
				}
				for(Thread th : workers) {
					th.join();
				}
				env.sync();
				long millis = (System.nanoTime()-start)/1_000_000;
				env.plan.setLatencyMillis(0);
				if( mode.equals("direct") ) {
					directMillis = millis;
				}
				line.append(String.format(" | %s %7d ms %7d ops", mode, millis, env.plan.total()));
				if( !mode.equals("direct") ) {
					line.append(String.format(" (x%.1f)", directMillis/(double) Math.max(1, millis)));
				}
				if( failed.get() > 0 ) {
					line.append(" FAILED");
				}
			}
		}
		System.out.println(line);
	}

	public static void main(String [] args) throws Exception {
		delay = args.length > 0 ? Long.parseLong(args[0]) : 1;
		scale = args.length > 1 ? Integer.parseInt(args[1]) : 1;
		root = Files.createTempDirectory("cache-perf").toFile();
		int files = 200*scale;
		System.out.println("delay per operation behind the cache: "+delay+" ms, scale "+scale+" (x = direct time / this time)");

		report("write "+files+" new files of 1 KiB", 1, 1000, 4<<20, null, (fs, id) -> {
			Random rnd = new Random(1);
			for(int i = 0; i < files; i++) {
				put(fs.getChild("n"+i), bytes(rnd, 1024));
			}
		});

		report("overwrite 1 file "+files*5+" times", 1, 1000, 4<<20, null, (fs, id) -> {
			Random rnd = new Random(2);
			for(int i = 0; i < files*5; i++) {
				put(fs.getChild("one"), bytes(rnd, 1024));
			}
		});

		Workload fill = (fs, id) -> {
			Random rnd = new Random(3);
			for(int i = 0; i < 100; i++) {
				put(fs.getChild("h"+i), bytes(rnd, 2048));
			}
		};
		report("read 100 hot files 20 times", 1, 1000, 4<<20, fill, (fs, id) -> {
			for(int pass = 0; pass < 20*scale; pass++) {
				for(int i = 0; i < 100; i++) {
					get(fs.getChild("h"+i));
				}
			}
		});

		report("read 100 files, cache holds 10", 1, 10, 4<<20, fill, (fs, id) -> {
			Random rnd = new Random(4);
			for(int i = 0; i < 1000*scale; i++) {
				get(fs.getChild("h"+rnd.nextInt(100)));
			}
		});

		report("read 100 files bigger than the limit", 1, 1000, 1024, fill, (fs, id) -> {
			for(int pass = 0; pass < 5*scale; pass++) {
				for(int i = 0; i < 100; i++) {
					get(fs.getChild("h"+i));
				}
			}
		});

		report("list a folder of 100 files 200 times", 1, 1000, 4<<20, fill, (fs, id) -> {
			for(int i = 0; i < 200*scale; i++) {
				fs.list();
			}
		});

		report("80% read 20% write, 4 threads", 4, 1000, 4<<20, fill, (fs, id) -> {
			Random rnd = new Random(10+id);
			for(int i = 0; i < 500*scale; i++) {
				FileSource f = fs.getChild("h"+rnd.nextInt(100));
				if( rnd.nextInt(5) == 0 ) {
					put(f, bytes(rnd, 2048));
				} else {
					get(f);
				}
			}
		});

		report("16 threads write own files", 16, 1000, 4<<20, null, (fs, id) -> {
			Random rnd = new Random(20+id);
			for(int i = 0; i < 50*scale; i++) {
				put(fs.getChild("t"+id+"-"+i), bytes(rnd, 1024));
			}
		});

		report("16 threads overwrite own file", 16, 1000, 4<<20, null, (fs, id) -> {
			Random rnd = new Random(40+id);
			for(int i = 0; i < 100*scale; i++) {
				put(fs.getChild("o"+id), bytes(rnd, 1024));
			}
		});

		report("16 threads read 100 hot files", 16, 1000, 4<<20, fill, (fs, id) -> {
			for(int pass = 0; pass < 5*scale; pass++) {
				for(int i = 0; i < 100; i++) {
					get(fs.getChild("h"+i));
				}
			}
		});

		report("16 threads 50% read 50% write", 16, 1000, 4<<20, fill, (fs, id) -> {
			Random rnd = new Random(60+id);
			for(int i = 0; i < 100*scale; i++) {
				FileSource f = fs.getChild("h"+rnd.nextInt(100));
				if( rnd.nextBoolean() ) {
					put(f, bytes(rnd, 2048));
				} else {
					get(f);
				}
			}
		});

		report("write 4 MiB file in 64 KiB pieces", 1, 1000, 8<<20, null, (fs, id) -> {
			byte [] piece = bytes(new Random(5), 64<<10);
			try (OutputStream out = fs.getChild("big").getOutputStream(false)) {
				for(int i = 0; i < 64; i++) {
					out.write(piece);
				}
			}
		});
		System.exit(0);
	}
}
