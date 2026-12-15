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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceTree;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.StreamOptions;

/**
 * A file of a {@link CachingFileSourceFactory}: its path is the path in the kept folder (the folder is /), and it is
 * the backing file system's own file in every way except that reads of its content and of a folder's names are
 * served from memory when they can be, and a change drops what was kept.
 *
 * @since 2.0.1
 */
public class CachingFileSource extends DelegatingFileSource {

	private static final long serialVersionUID = 1L;

	private final CachingFileSourceFactory factory;
	private final String path;

	CachingFileSource(CachingFileSourceFactory factory, FileSourceTree tree, String path, FileSource real) {
		super(tree, path, real, false);
		this.factory = factory;
		this.path = path;
	}

	CachingFileSourceFactory factory() {
		return factory;
	}

	@Override
	public boolean equals(Object obj) {
		return obj instanceof CachingFileSource && ((CachingFileSource) obj).factory == factory && super.equals(obj);
	}

	@Override
	public int hashCode() {
		return path.hashCode();
	}

	@Override
	public FileSourceFactory getFileSourceFactory() {
		return factory;
	}

	// ---- this file as the file system names it, not as the backing file system does (a handle to the real file would
	// ---- let a change skip the cache)

	/** the path in this file system: the backing folder's own path is not shown */
	@Override
	public String getCanonicalPath() throws IOException {
		String ret = factory.virtualOf(real().getCanonicalPath());
		if( ret == null ) {
			throw new IOException(path+": leads outside the kept folder");
		}
		return ret;
	}

	/** the same file at its path in this file system (not the real file, which is not cached) */
	@Override
	public FileSource getCanonicalFile() throws IOException {
		return factory.createFileSource(getCanonicalPath());
	}

	/** a path over this file, so it stays in this file system (not a path of the real file) */
	@Override
	public java.nio.file.Path toPath() {
		return new us.bringardner.parley.files.java.file.FileSourcePath(this);
	}

	@Override
	public java.net.URI toURI() {
		return toPath().toUri();
	}

	/** a URL names its file system by type and settings, and the backing folder is neither */
	@Override
	public java.net.URL toURL() throws java.net.MalformedURLException {
		throw new java.net.MalformedURLException(path+": a file of a caching file system has no URL");
	}

	/** what a link leads to: a file of this file system when it is inside the kept folder, else the real file */
	@Override
	public FileSource getLinkedTo() throws IOException {
		FileSource to = real().getLinkedTo();
		if( to == null ) {
			return null;
		}
		String inside = factory.virtualOf(to.getCanonicalPath());
		return inside == null ? to : factory.createFileSource(inside);
	}

	// ---- reading

	@Override
	public InputStream getInputStream() throws IOException {
		byte [] data = factory.contentOf(path, real());
		return data == null ? super.getInputStream() : new ByteArrayInputStream(data);
	}

	@Override
	public InputStream getInputStream(StreamOptions options) throws IOException {
		byte [] data = factory.contentOf(path, real());
		return data == null ? super.getInputStream(options) : new ByteArrayInputStream(data);
	}

	@Override
	public InputStream getInputStream(long startingPosition) throws IOException {
		byte [] data = factory.contentOf(path, real());
		if( data == null || startingPosition < 0 || startingPosition > data.length ) {
			return super.getInputStream(startingPosition);
		}
		return new ByteArrayInputStream(data, (int) startingPosition, data.length-(int) startingPosition);
	}

	@Override
	public InputStream getInputStream(long startingPosition, StreamOptions options) throws IOException {
		byte [] data = factory.contentOf(path, real());
		if( data == null || startingPosition < 0 || startingPosition > data.length ) {
			return super.getInputStream(startingPosition, options);
		}
		return new ByteArrayInputStream(data, (int) startingPosition, data.length-(int) startingPosition);
	}

	@Override
	public FileSource[] listFiles() throws IOException {
		String [] names = factory.namesIn(path, real());
		if( names == null ) {
			return null;
		}
		FileSource [] ret = new FileSource[names.length];
		for(int idx = 0; idx < names.length; idx++) {
			ret[idx] = factory.child(path, names[idx], real());
		}
		return ret;
	}

	// ---- changing

	@Override
	public boolean createNewFile() throws IOException {
		try {
			return super.createNewFile();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean delete() throws IOException {
		try {
			return super.delete();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean mkdir() throws IOException {
		try {
			return super.mkdir();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean mkdirs() throws IOException {
		try {
			return super.mkdirs();
		} finally {
			factory.changedWithAncestors(path);
		}
	}

	private CachingFileSource sameFileSystem(FileSource dest) throws IOException {
		if( !(dest instanceof CachingFileSource) || ((CachingFileSource) dest).factory != factory ) {
			throw new IOException(path+": can only be moved within this file system");
		}
		return (CachingFileSource) dest;
	}

	/** a folder that moves takes everything under it, which can't be followed path by path */
	private void renamed(CachingFileSource dest, boolean wasFolder) {
		if( wasFolder ) {
			factory.changedEverywhere();
		} else {
			factory.changed(path);
			factory.changed(dest.path);
		}
	}

	@Override
	public boolean renameTo(FileSource dest) throws IOException {
		CachingFileSource to = sameFileSystem(dest);
		boolean wasFolder = real().isDirectory();
		try {
			return super.renameTo(to);
		} finally {
			renamed(to, wasFolder);
		}
	}

	@Override
	public boolean renameTo(FileSource dest, boolean replaceExisting) throws IOException {
		CachingFileSource to = sameFileSystem(dest);
		boolean wasFolder = real().isDirectory();
		try {
			return super.renameTo(to, replaceExisting);
		} finally {
			renamed(to, wasFolder);
		}
	}

	@Override
	public OutputStream getOutputStream() throws IOException {
		return getOutputStream(false);
	}

	@Override
	public OutputStream getOutputStream(boolean append) throws IOException {
		return factory.forgetting(super.getOutputStream(append), path);
	}

	@Override
	public OutputStream getOutputStream(boolean append, StreamOptions options) throws IOException {
		return factory.forgetting(super.getOutputStream(append, options), path);
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		return forgetting(mode, super.getRandomAccessStream(mode));
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode, StreamOptions options) throws IOException {
		return forgetting(mode, super.getRandomAccessStream(mode, options));
	}

	/** a stream that can write forgets what is kept for its file when it is opened and when it is closed */
	private IRandomAccessStream forgetting(String mode, IRandomAccessStream stream) {
		if( mode == null || mode.indexOf('w') < 0 ) {
			return stream;
		}
		factory.changed(path);
		InvocationHandler h = (proxy, method, args) -> {
			try {
				return method.invoke(stream, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			} finally {
				if( method.getName().equals("close") ) {
					factory.changed(path);
				}
			}
		};
		return (IRandomAccessStream) Proxy.newProxyInstance(IRandomAccessStream.class.getClassLoader(),
				new Class<?>[] {IRandomAccessStream.class}, h);
	}
}
