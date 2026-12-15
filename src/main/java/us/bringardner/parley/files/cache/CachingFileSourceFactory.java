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
import java.net.URL;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import us.bringardner.parley.core.cache.ExpiringCache;
import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceTree;
import us.bringardner.parley.files.tree.VirtualFileSourceFactory;

/**
 * A file system that keeps what it has read from another file system (the backing file system) in memory, so
 * the next read of the same file, or the next listing of the same folder, does not go back to it.
 * <p>
 * The backing folder is the top (/) of this file system, as it is for
 * {@link us.bringardner.parley.files.tree.ConfinedFileSourceFactory}. Everything that changes a file goes through to the backing file
 * system before the call returns (write-through), and drops what was kept for it, so the next read sees what was written.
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

	/** the most a single array can hold, with room for the JVM's own header */
	private static final long LARGEST_FILE_BYTES = Integer.MAX_VALUE-16;

	/** the answer for a file that is too large to keep: it is read from the backing file system each time */
	private static final byte [] TOO_LARGE = new byte[0];

	private final FileSource backing;
	private final String backingCanonical;
	private final int maxCachedFiles;
	private final long maxFileBytes;
	private final String label;
	private final FileSourceTree view = new View();
	private final FileSource root;
	private volatile FileSource current;

	private final ExpiringCache<String, byte[]> content;
	private final ExpiringCache<String, String[]> listings;
	/** counts every change made through this file system, so a read that was in flight during a change keeps nothing */
	private final AtomicLong changes = new AtomicLong();

	/**
	 * @param backing the folder that is kept; it is the top of this file system
	 * @param maxCachedFiles how many files, and how many folders, are kept in memory; 1 or more
	 * @param maxFileBytes the largest file that is kept in memory; 1 or more
	 * @param label what the file system is called in a title; null for none
	 * @throws IOException if backing is not a folder
	 */
	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes, String label) throws IOException {
		if( backing == null || !backing.isDirectory() ) {
			throw new IOException("A caching file system needs a folder to keep: "+backing);
		}
		if( maxCachedFiles < 1 ) {
			throw new IllegalArgumentException(PROPERTY_MAX_CACHED_FILES+" must be at least 1: "+maxCachedFiles);
		}
		if( maxFileBytes < 1 || maxFileBytes > LARGEST_FILE_BYTES ) {
			throw new IllegalArgumentException(PROPERTY_MAX_FILE_BYTES+" must be from 1 to "+LARGEST_FILE_BYTES+": "+maxFileBytes);
		}
		this.backing = backing;
		this.backingCanonical = backing.getCanonicalPath();
		this.maxCachedFiles = maxCachedFiles;
		this.maxFileBytes = maxFileBytes;
		this.label = label == null || label.isBlank() ? null : label.trim();
		this.content = new ExpiringCache<>(maxCachedFiles);
		this.listings = new ExpiringCache<>(maxCachedFiles);
		this.root = new CachingFileSource(this, view, "/", backing);
		this.current = root;
	}

	public CachingFileSourceFactory(FileSource backing, int maxCachedFiles, long maxFileBytes) throws IOException {
		this(backing, maxCachedFiles, maxFileBytes, null);
	}

	/** the defaults: {@link #DEFAULT_MAX_CACHED_FILES} files of up to {@link #DEFAULT_MAX_FILE_BYTES} bytes */
	public CachingFileSourceFactory(FileSource backing) throws IOException {
		this(backing, DEFAULT_MAX_CACHED_FILES, DEFAULT_MAX_FILE_BYTES);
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
		ExpiringCache.Kept<byte[]> kept = content.get(path);
		byte [] data;
		if( kept != null ) {
			data = kept.value();
		} else {
			long generation = content.generation();
			long stamp = changes.get();
			data = load(real);
			if( changes.get() == stamp ) {
				content.put(path, data, ExpiringCache.FOREVER_NANOS, generation);
			}
		}
		return data == TOO_LARGE ? null : data;
	}

	private byte [] load(FileSource real) throws IOException {
		try (InputStream in = real.getInputStream()) {
			// (one byte more than is kept tells a file that is too large from one that just fits)
			byte [] data = in.readNBytes((int) maxFileBytes+1);
			return data.length > maxFileBytes ? TOO_LARGE : data;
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
		ExpiringCache.Kept<String[]> kept = listings.get(path);
		if( kept != null ) {
			return kept.value();
		}
		long generation = listings.generation();
		long stamp = changes.get();
		String [] names = real.list();
		if( names != null && changes.get() == stamp ) {
			listings.put(path, names, ExpiringCache.FOREVER_NANOS, generation);
		}
		return names;
	}

	/** what is kept for a file or folder that was just changed, and for the folder it is in, is forgotten */
	void changed(String path) {
		changes.incrementAndGet();
		content.remove(path);
		listings.remove(path);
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
		content.clear();
		listings.clear();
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
		ret.setProperty("backing", backing.getAbsolutePath());
		ret.setProperty(PROPERTY_MAX_CACHED_FILES, Integer.toString(maxCachedFiles));
		ret.setProperty(PROPERTY_MAX_FILE_BYTES, Long.toString(maxFileBytes));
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
		FileSource real = linkable(newFileLink);
		real.getFileSourceFactory().createSymbolicLink(real, DelegatingFileSource.unwrap(existingFile));
		changedAfterLink(newFileLink);
		return newFileLink;
	}

	@Override
	public FileSource createSymbolicLink(FileSource newFileLink, String linkText) throws IOException {
		FileSource real = linkable(newFileLink);
		real.getFileSourceFactory().createSymbolicLink(real, linkText);
		changedAfterLink(newFileLink);
		return newFileLink;
	}

	@Override
	public FileSource createLink(FileSource newFileLink, FileSource existingFile) throws IOException {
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
		return new java.io.OutputStream() {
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
		};
	}

}
