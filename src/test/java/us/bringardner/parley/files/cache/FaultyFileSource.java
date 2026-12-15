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
import java.io.InputStream;
import java.io.OutputStream;

import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceProgress;
import us.bringardner.parley.files.FileSourceTree;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.StreamOptions;
import us.bringardner.parley.files.Syncable;

/**
 * A folder of any file system, as a file system whose operations a {@link FaultPlan} can count, slow and fail. Its
 * path is /, and what it hands out (children, parents) is faulty too. A test gives it to a caching file system as the
 * backing folder, and keeps the real folder to look at what really reached the store.
 */
public class FaultyFileSource extends DelegatingFileSource {

	private static final long serialVersionUID = 1L;

	private final transient FaultPlan plan;

	/**
	 * @param base the folder that becomes the top
	 * @param plan what happens to the operations on it and on everything below it
	 */
	public static FaultyFileSource of(FileSource base, FaultPlan plan) {
		return new FaultyFileSource(plan, new Tree(base, plan), "/", base);
	}

	private FaultyFileSource(FaultPlan plan, FileSourceTree tree, String path, FileSource real) {
		super(tree, path, real, false);
		this.plan = plan;
	}

	/** @return the plan of this file */
	public FaultPlan plan() {
		return plan;
	}

	private static final class Tree implements FileSourceTree {
		private static final long serialVersionUID = 1L;
		private final transient FileSource base;
		private final transient FaultPlan plan;

		Tree(FileSource base, FaultPlan plan) {
			this.base = base;
			this.plan = plan;
		}

		@Override
		public FileSource createFileSource(String path) throws IOException {
			FileSource real = base;
			StringBuilder logical = new StringBuilder();
			for(String part : path.split("/")) {
				if( !part.isEmpty() ) {
					real = real.getChild(part);
					logical.append('/').append(part);
				}
			}
			return new FaultyFileSource(plan, this, logical.length() == 0 ? "/" : logical.toString(), real);
		}

		@Override
		public FileSource inTree(String path, FileSource file) throws IOException {
			return new FaultyFileSource(plan, this, path, file);
		}

		@Override
		public java.util.Set<String> connectionsIn(String folder) {
			return java.util.Collections.emptySet();
		}

		@Override
		public String parentPath(String path) {
			int idx = path.lastIndexOf('/');
			return idx <= 0 ? (path.equals("/") ? null : "/") : path.substring(0, idx);
		}

		@Override
		public String join(String folder, String name) {
			return folder.endsWith("/") ? folder+name : folder+"/"+name;
		}
	}

	// ---- reading

	@Override
	public InputStream getInputStream() throws IOException {
		plan.before("read");
		return super.getInputStream();
	}

	@Override
	public InputStream getInputStream(StreamOptions options) throws IOException {
		plan.before("read");
		return super.getInputStream(options);
	}

	@Override
	public InputStream getInputStream(long startingPosition) throws IOException {
		plan.before("read");
		return super.getInputStream(startingPosition);
	}

	@Override
	public InputStream getInputStream(long startingPosition, StreamOptions options) throws IOException {
		plan.before("read");
		return super.getInputStream(startingPosition, options);
	}

	@Override
	public FileSource[] listFiles() throws IOException {
		plan.before("list");
		return super.listFiles();
	}

	@Override
	public FileSource[] listFiles(FileSourceProgress progress) throws IOException {
		plan.before("list");
		return super.listFiles(progress);
	}

	@Override
	public boolean exists() throws IOException {
		plan.before("stat");
		return super.exists();
	}

	@Override
	public boolean isFile() throws IOException {
		plan.before("stat");
		return super.isFile();
	}

	@Override
	public boolean isDirectory() throws IOException {
		plan.before("stat");
		return super.isDirectory();
	}

	@Override
	public long length() throws IOException {
		plan.before("stat");
		return super.length();
	}

	@Override
	public long lastModified() throws IOException {
		plan.before("stat");
		return super.lastModified();
	}

	// ---- changing

	@Override
	public OutputStream getOutputStream() throws IOException {
		plan.before("write");
		return counting(super.getOutputStream());
	}

	@Override
	public OutputStream getOutputStream(boolean append) throws IOException {
		plan.before("write");
		return counting(super.getOutputStream(append));
	}

	@Override
	public OutputStream getOutputStream(boolean append, StreamOptions options) throws IOException {
		plan.before("write");
		return counting(super.getOutputStream(append, options));
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		plan.before("random");
		return super.getRandomAccessStream(mode);
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode, StreamOptions options) throws IOException {
		plan.before("random");
		return super.getRandomAccessStream(mode, options);
	}

	@Override
	public boolean createNewFile() throws IOException {
		plan.before("create");
		return super.createNewFile();
	}

	@Override
	public boolean delete() throws IOException {
		plan.before("delete");
		return super.delete();
	}

	@Override
	public boolean mkdir() throws IOException {
		plan.before("mkdir");
		return super.mkdir();
	}

	@Override
	public boolean mkdirs() throws IOException {
		plan.before("mkdir");
		return super.mkdirs();
	}

	@Override
	public boolean renameTo(FileSource dest) throws IOException {
		plan.before("rename");
		return super.renameTo(dest);
	}

	@Override
	public boolean renameTo(FileSource dest, boolean replaceExisting) throws IOException {
		plan.before("rename");
		return super.renameTo(dest, replaceExisting);
	}

	/** a stream that fails after the plan's number of bytes, and passes sync on */
	private OutputStream counting(OutputStream out) {
		long limit = plan.failWritesAfterBytes();
		class Counting extends OutputStream implements Syncable {
			private long written;

			private void room(int more) throws IOException {
				if( limit >= 0 && written+more > limit ) {
					throw new IOException(FaultPlan.INJECTED+": write after "+written+" bytes");
				}
				written += more;
			}

			@Override
			public void write(int b) throws IOException {
				room(1);
				out.write(b);
			}

			@Override
			public void write(byte[] b, int off, int len) throws IOException {
				room(len);
				out.write(b, off, len);
			}

			@Override
			public void flush() throws IOException {
				out.flush();
			}

			@Override
			public void sync() throws IOException {
				if( out instanceof Syncable ) {
					((Syncable) out).sync();
				}
			}

			@Override
			public void close() throws IOException {
				out.close();
			}
		}
		return new Counting();
	}
}
