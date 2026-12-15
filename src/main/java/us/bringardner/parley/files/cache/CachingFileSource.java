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
import us.bringardner.parley.files.FileSourceCapabilities;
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

	// ---- a file that has been written and is waiting to be sent to the backing file system is answered from memory

	@Override
	public boolean exists() throws IOException {
		return factory.waiting(path) != null || super.exists();
	}

	@Override
	public boolean isFile() throws IOException {
		return factory.waiting(path) != null || super.isFile();
	}

	@Override
	public boolean isDirectory() throws IOException {
		return factory.waiting(path) == null && super.isDirectory();
	}

	@Override
	public long length() throws IOException {
		WriteBehind.Dirty waiting = factory.waiting(path);
		return waiting != null ? waiting.data.length : super.length();
	}

	@Override
	public long lastModified() throws IOException {
		WriteBehind.Dirty waiting = factory.waiting(path);
		return waiting != null ? waiting.modified : super.lastModified();
	}

	/** an ordered file system: what is done through it reaches the backing file system in the order it was done */
	@Override
	public FileSourceCapabilities getCapabilities() {
		return super.getCapabilities().withOrderedOperations(true);
	}

	// ---- what the backing file system answers about a file that may still be waiting there: it is sent first

	@Override
	public long getCreateDate() throws java.io.IOException {
		factory.settle(path);
		return super.getCreateDate();
	}

	@Override
	public boolean canRead() throws java.io.IOException {
		factory.settle(path);
		return super.canRead();
	}

	@Override
	public boolean canWrite() throws java.io.IOException {
		factory.settle(path);
		return super.canWrite();
	}

	@Override
	public boolean canExecute() throws java.io.IOException {
		factory.settle(path);
		return super.canExecute();
	}

	@Override
	public boolean canOwnerRead() throws java.io.IOException {
		factory.settle(path);
		return super.canOwnerRead();
	}

	@Override
	public boolean canOwnerWrite() throws java.io.IOException {
		factory.settle(path);
		return super.canOwnerWrite();
	}

	@Override
	public boolean canOwnerExecute() throws java.io.IOException {
		factory.settle(path);
		return super.canOwnerExecute();
	}

	@Override
	public boolean canGroupRead() throws java.io.IOException {
		factory.settle(path);
		return super.canGroupRead();
	}

	@Override
	public boolean canGroupWrite() throws java.io.IOException {
		factory.settle(path);
		return super.canGroupWrite();
	}

	@Override
	public boolean canGroupExecute() throws java.io.IOException {
		factory.settle(path);
		return super.canGroupExecute();
	}

	@Override
	public boolean canOtherRead() throws java.io.IOException {
		factory.settle(path);
		return super.canOtherRead();
	}

	@Override
	public boolean canOtherWrite() throws java.io.IOException {
		factory.settle(path);
		return super.canOtherWrite();
	}

	@Override
	public boolean canOtherExecute() throws java.io.IOException {
		factory.settle(path);
		return super.canOtherExecute();
	}

	@Override
	public byte[] head(int a0) throws java.io.IOException {
		factory.settle(path);
		return super.head(a0);
	}

	@Override
	public byte[] tail(int a0) throws java.io.IOException {
		factory.settle(path);
		return super.tail(a0);
	}

	@Override
	public boolean isHidden() throws java.io.IOException {
		factory.settle(path);
		return super.isHidden();
	}

	@Override
	public long contentLength() throws java.io.IOException {
		factory.settle(path);
		return super.contentLength();
	}

	@Override
	public long contentLastModified() throws java.io.IOException {
		factory.settle(path);
		return super.contentLastModified();
	}

	@Override
	public long lastAccessTime() throws java.io.IOException {
		factory.settle(path);
		return super.lastAccessTime();
	}

	@Override
	public long creationTime() throws java.io.IOException {
		factory.settle(path);
		return super.creationTime();
	}

	@Override
	public boolean setLastModifiedTime(long a0) throws java.io.IOException {
		factory.settle(path);
		return super.setLastModifiedTime(a0);
	}

	@Override
	public boolean setLastAccessTime(long a0) throws java.io.IOException {
		factory.settle(path);
		return super.setLastAccessTime(a0);
	}

	@Override
	public boolean setCreateTime(long a0) throws java.io.IOException {
		factory.settle(path);
		return super.setCreateTime(a0);
	}

	@Override
	public boolean setExecutable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setExecutable(a0);
	}

	@Override
	public boolean setReadable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setReadable(a0);
	}

	@Override
	public boolean setWritable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setWritable(a0);
	}

	@Override
	public boolean setExecutable(boolean a0, boolean a1) throws java.io.IOException {
		factory.settle(path);
		return super.setExecutable(a0, a1);
	}

	@Override
	public boolean setReadable(boolean a0, boolean a1) throws java.io.IOException {
		factory.settle(path);
		return super.setReadable(a0, a1);
	}

	@Override
	public boolean setWritable(boolean a0, boolean a1) throws java.io.IOException {
		factory.settle(path);
		return super.setWritable(a0, a1);
	}

	@Override
	public boolean setOwnerExecutable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOwnerExecutable(a0);
	}

	@Override
	public boolean setOwnerReadable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOwnerReadable(a0);
	}

	@Override
	public boolean setOwnerWritable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOwnerWritable(a0);
	}

	@Override
	public boolean setGroupExecutable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setGroupExecutable(a0);
	}

	@Override
	public boolean setGroupReadable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setGroupReadable(a0);
	}

	@Override
	public boolean setGroupWritable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setGroupWritable(a0);
	}

	@Override
	public boolean setOtherExecutable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOtherExecutable(a0);
	}

	@Override
	public boolean setOtherReadable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOtherReadable(a0);
	}

	@Override
	public boolean setOtherWritable(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOtherWritable(a0);
	}

	@Override
	public boolean setReadOnly() throws java.io.IOException {
		factory.settle(path);
		return super.setReadOnly();
	}

	@Override
	public us.bringardner.parley.files.ISeekableInputStream getSeekableInputStream(us.bringardner.parley.files.StreamOptions a0) throws java.io.IOException {
		factory.settle(path);
		return super.getSeekableInputStream(a0);
	}

	@Override
	public long getVersion() throws java.io.IOException {
		factory.settle(path);
		return super.getVersion();
	}

	@Override
	public long getVersionDate() throws java.io.IOException {
		factory.settle(path);
		return super.getVersionDate();
	}

	@Override
	public boolean setVersionDate(long a0) throws java.io.IOException {
		factory.settle(path);
		return super.setVersionDate(a0);
	}

	@Override
	public boolean setVersion(long a0, boolean a1) throws java.io.IOException {
		factory.settle(path);
		return super.setVersion(a0, a1);
	}

	@Override
	public long getMaxVersion() throws java.io.IOException {
		factory.settle(path);
		return super.getMaxVersion();
	}

	@Override
	public String getLinkText() throws java.io.IOException {
		factory.settle(path);
		return super.getLinkText();
	}

	@Override
	public java.nio.file.attribute.UserDefinedFileAttributeView getUserDefinedFileAttributeView() throws java.io.IOException {
		factory.settle(path);
		return super.getUserDefinedFileAttributeView();
	}

	@Override
	public us.bringardner.parley.files.ISeekableInputStream getSeekableInputStream() throws java.io.IOException {
		factory.settle(path);
		return super.getSeekableInputStream();
	}

	@Override
	public java.nio.file.attribute.GroupPrincipal getGroup() throws java.io.IOException {
		factory.settle(path);
		return super.getGroup();
	}

	@Override
	public boolean setGroup(java.nio.file.attribute.GroupPrincipal a0) throws java.io.IOException {
		factory.settle(path);
		return super.setGroup(a0);
	}

	@Override
	public java.nio.file.attribute.UserPrincipal getOwner() throws java.io.IOException {
		factory.settle(path);
		return super.getOwner();
	}

	@Override
	public boolean setOwner(java.nio.file.attribute.UserPrincipal a0) throws java.io.IOException {
		factory.settle(path);
		return super.setOwner(a0);
	}

	@Override
	public boolean setLastModified(long a0) throws java.io.IOException {
		factory.settle(path);
		return super.setLastModified(a0);
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock tryLock() throws java.io.IOException {
		factory.settle(path);
		return super.tryLock();
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock tryLock(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.tryLock(a0);
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock tryLock(long a0, long a1, boolean a2) throws java.io.IOException {
		factory.settle(path);
		return super.tryLock(a0, a1, a2);
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock lock() throws java.io.IOException {
		factory.settle(path);
		return super.lock();
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock lock(boolean a0) throws java.io.IOException {
		factory.settle(path);
		return super.lock(a0);
	}

	@Override
	public us.bringardner.parley.files.lock.FileSourceLock lock(long a0, long a1, boolean a2) throws java.io.IOException {
		factory.settle(path);
		return super.lock(a0, a1, a2);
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
		factory.settle();
		try {
			return super.createNewFile();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean delete() throws IOException {
		factory.settle();
		try {
			return super.delete();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean mkdir() throws IOException {
		factory.settle();
		try {
			return super.mkdir();
		} finally {
			factory.changed(path);
		}
	}

	@Override
	public boolean mkdirs() throws IOException {
		factory.settle();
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
		factory.settle();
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
		factory.settle();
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
		if( factory.isBehind() ) {
			return factory.behindStream(path, real(), append);
		}
		return factory.forgetting(super.getOutputStream(append), path);
	}

	@Override
	public OutputStream getOutputStream(boolean append, StreamOptions options) throws IOException {
		if( factory.isBehind() ) {
			// (the options are for the stream to the backing file system; the waiting content is sent with its defaults)
			return factory.behindStream(path, real(), append);
		}
		return factory.forgetting(super.getOutputStream(append, options), path);
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		factory.settle();
		return forgetting(mode, super.getRandomAccessStream(mode));
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode, StreamOptions options) throws IOException {
		factory.settle();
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
