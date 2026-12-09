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

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.util.Properties;
import java.util.Set;

import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceTree;

/**
 * A folder of another file system as a whole file system of its own: its path is /, nothing above it
 * can be named, and nothing in it that leads outside it can be reached. A path is cleaned of "." and ".."
 * (which never go above /), and a file or link inside the folder whose real location is outside it
 * (a symbolic link to /etc, say) is refused: it can't be opened, and a listing leaves it out. The files
 * are {@link ConfinedFileSource}s, so what the folder's own file system does, they do.
 * <p>
 * Optionally the folder is read only, or has a size limit (the bytes under it, counted when a file is
 * opened for writing and as it is written). Symbolic links can't be made in it.
 * </p>
 */
public class ConfinedFileSourceFactory extends FileSourceFactory {

	private static final long serialVersionUID = 1L;
	public static final String FACTORY_ID = "folder";

	private final FileSource folder;
	private final String folderCanonical;
	private final long quotaBytes;
	private final boolean readOnly;
	private final String label;
	private final FileSourceTree view = new View();
	private final FileSource root;
	private volatile FileSource current;

	/**
	 * @param folder the folder that is /
	 * @param quotaBytes the most the folder may hold, 0 for no limit
	 * @param readOnly nothing in it can be changed
	 */
	public ConfinedFileSourceFactory(FileSource folder, long quotaBytes, boolean readOnly) throws IOException {
		this(folder, quotaBytes, readOnly, null);
	}

	/**
	 * @param label what a browser shows for it ("home" shows as folder:home), or null for just "folder"
	 */
	public ConfinedFileSourceFactory(FileSource folder, long quotaBytes, boolean readOnly, String label) throws IOException {
		if( folder == null || !folder.isDirectory() ) {
			throw new IOException("A confined file system needs a folder: "+folder);
		}
		this.folder = folder;
		this.folderCanonical = folder.getCanonicalPath();
		this.quotaBytes = Math.max(0, quotaBytes);
		this.readOnly = readOnly;
		this.label = label == null || label.isBlank() ? null : label.trim();
		this.root = new ConfinedFileSource(this, view, "/", folder);
		this.current = root;
	}

	public ConfinedFileSourceFactory(FileSource folder) throws IOException {
		this(folder, 0, false);
	}

	/** the top of the folder, the file whose path is / */
	public FileSource root() {
		return root;
	}

	public boolean isReadOnlyFolder() {
		return readOnly;
	}

	public long quotaBytes() {
		return quotaBytes;
	}

	/** the bytes in the folder now (links are not followed) */
	public long usedBytes() throws IOException {
		return used(folder);
	}

	private static long used(FileSource dir) throws IOException {
		long total = 0;
		FileSource [] kids = dir.listFiles();
		if( kids == null ) {
			return 0;
		}
		for(FileSource kid : kids) {
			if( kid.getLinkedTo() != null ) {
				continue;
			}
			total += kid.isDirectory() ? used(kid) : kid.length();
		}
		return total;
	}

	/** false if file (a file of the folder's own file system) is, really, not in the folder */
	boolean inside(FileSource file) {
		try {
			return isSameOrDescendant(folderCanonical, file.getCanonicalPath());
		} catch (IOException e) {
			return false;
		}
	}

	/** the file under the folder for path, a cleaned path of this file system */
	FileSource realFor(String path) throws IOException {
		FileSource ret = folder;
		for(String part : path.split("/")) {
			if( !part.isEmpty() ) {
				ret = ret.getChild(part);
			}
		}
		return ret;
	}

	/** the path in the folder of a real canonical path inside it */
	String virtualOf(String canonical) {
		String rest = canonical.substring(Math.min(canonical.length(), folderCanonical.length())).replace('\\', '/');
		return rest.isEmpty() ? "/" : rest.startsWith("/") ? rest : "/"+rest;
	}

	/** an OutputStream that fails when the folder would hold more than its limit */
	OutputStream limited(OutputStream out, FileSource real, boolean append) throws IOException {
		if( quotaBytes == 0 ) {
			return out;
		}
		// (what is under the folder now, less this file if it is about to be replaced)
		long base = usedBytes()-(append || !real.exists() ? 0 : real.length());
		long [] written = {0};
		return new OutputStream() {
			private void room(int more) throws IOException {
				written[0] += more;
				if( base+written[0] > quotaBytes ) {
					throw new IOException("Over the size limit of this folder ("+quotaBytes+" bytes)");
				}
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
			public void close() throws IOException {
				out.close();
			}
		};
	}

	/** the folder's own limit for growing a file to length bytes, for random access writes */
	void checkRoom(long used, long more) throws IOException {
		if( quotaBytes != 0 && used+more > quotaBytes ) {
			throw new IOException("Over the size limit of this folder ("+quotaBytes+" bytes)");
		}
	}

	private class View implements FileSourceTree {

		private static final long serialVersionUID = 1L;

		@Override
		public FileSource createFileSource(String path) throws IOException {
			return ConfinedFileSourceFactory.this.createFileSource(path);
		}

		@Override
		public FileSource inTree(String path, FileSource file) throws IOException {
			return new ConfinedFileSource(ConfinedFileSourceFactory.this, this, path, file);
		}

		@Override
		public Set<String> connectionsIn(String folder) {
			return java.util.Collections.emptySet();
		}

		@Override
		public String parentPath(String path) {
			return VirtualFileSourceFactory.parentPath(path);
		}

		@Override
		public String join(String folder, String name) {
			return VirtualFileSourceFactory.join(folder, name);
		}
	}

	@Override
	public FileSource createFileSource(String fullPath) throws IOException {
		String base = fullPath.startsWith("/") ? fullPath : current.getAbsolutePath()+"/"+fullPath;
		String path = VirtualFileSourceFactory.logicalPath(base);
		if( path.isEmpty() ) {
			path = "/";
		}
		FileSource real = realFor(path);
		if( !inside(real) ) {
			throw new IOException(fullPath+": leads outside this folder");
		}
		return path.equals("/") ? root : new ConfinedFileSource(this, view, path, real);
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
		if( !(dir instanceof ConfinedFileSource) ) {
			throw new IOException("The current folder has to be a file of this folder");
		}
		current = dir;
	}

	/** /tmp in the folder, not the server's */
	@Override
	public FileSource getTempDirectory() throws IOException {
		FileSource tmp = createFileSource("/tmp");
		if( !readOnly && !tmp.exists() ) {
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

	@Override
	protected void disConnectImpl() throws IOException {
	}

	@Override
	public FileSourceFactory createThreadSafeCopy() {
		return this;
	}

	@Override
	public Properties getConnectProperties() {
		Properties ret = new Properties();
		ret.setProperty("folder", folder.getAbsolutePath());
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
		throw new IOException("Symbolic links can't be made in a confined folder");
	}

	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, String linkText) throws IOException {
		throw new IOException("Symbolic links can't be made in a confined folder");
	}

	@Override
	public FileSource createLink(FileSource newFileLink, FileSource existingFile) throws IOException {
		if( readOnly ) {
			throw new IOException("This folder is read only");
		}
		if( !(newFileLink instanceof DelegatingFileSource) || !(existingFile instanceof DelegatingFileSource) ) {
			throw new IOException("A link in a confined folder is between files of the folder");
		}
		FileSource real = DelegatingFileSource.unwrap(newFileLink);
		real.getFileSourceFactory().createLink(real, DelegatingFileSource.unwrap(existingFile));
		return newFileLink;
	}
}
