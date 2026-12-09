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
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;

import us.bringardner.parley.files.DelegatingFileSource;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceFilter;
import us.bringardner.parley.files.FileSourceProgress;
import us.bringardner.parley.files.FileSourceTree;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.StreamOptions;

/**
 * A file of a {@link ConfinedFileSourceFactory}: its path is the path in the folder (the folder is /),
 * everything else is the folder's own file's. What leads outside the folder is left out of listings and
 * can't be opened by name, and in a read only folder nothing changes.
 */
public class ConfinedFileSource extends DelegatingFileSource {

	private static final long serialVersionUID = 1L;

	private final ConfinedFileSourceFactory factory;
	private final String path;

	ConfinedFileSource(ConfinedFileSourceFactory factory, FileSourceTree tree, String path, FileSource real) {
		super(tree, path, real, false);
		this.factory = factory;
		this.path = path;
	}

	@Override
	public boolean equals(Object obj) {
		return obj instanceof ConfinedFileSource && ((ConfinedFileSource) obj).factory == factory && super.equals(obj);
	}

	@Override
	public int hashCode() {
		return path.hashCode();
	}

	private boolean isRoot() {
		return path.equals("/");
	}

	private void writable() throws IOException {
		if( factory.isReadOnlyFolder() ) {
			throw new IOException(path+": this folder is read only");
		}
	}

	private void notRoot() throws IOException {
		if( isRoot() ) {
			throw new IOException("/: the top of the folder can't be removed or moved");
		}
	}

	@Override
	public FileSourceFactory getFileSourceFactory() {
		return factory;
	}

	/** the path in the folder: the folder's own path is not shown */
	@Override
	public String getCanonicalPath() throws IOException {
		if( !factory.inside(real()) ) {
			throw new IOException(path+": leads outside this folder");
		}
		return factory.virtualOf(real().getCanonicalPath());
	}

	/** the same file at its path in the folder (not the real file, which isn't confined) */
	@Override
	public FileSource getCanonicalFile() throws IOException {
		return factory.createFileSource(getCanonicalPath());
	}

	/** a path over this file, so it stays in the folder (not a path of the real file) */
	@Override
	public java.nio.file.Path toPath() {
		return new us.bringardner.parley.files.java.file.FileSourcePath(this);
	}

	@Override
	public java.net.URI toURI() {
		return toPath().toUri();
	}

	/** a URL names its file system by type and settings, and the folder's real top is neither */
	@Override
	public java.net.URL toURL() throws java.net.MalformedURLException {
		throw new java.net.MalformedURLException(path+": a file of a confined folder has no URL");
	}

	@Override
	public FileSource getLinkedTo() throws IOException {
		FileSource to = real().getLinkedTo();
		if( to == null ) {
			return null;
		}
		if( !factory.inside(to) ) {
			throw new IOException(path+": leads outside this folder");
		}
		return factory.createFileSource(factory.virtualOf(to.getCanonicalPath()));
	}

	private FileSource [] inside(FileSource [] all) {
		if( all == null ) {
			return null;
		}
		List<FileSource> ret = new ArrayList<>();
		for(FileSource f : all) {
			if( factory.inside(DelegatingFileSource.unwrap(f)) ) {
				ret.add(f);
			}
		}
		return ret.toArray(new FileSource[ret.size()]);
	}

	@Override
	public FileSource[] listFiles() throws IOException {
		return inside(super.listFiles());
	}

	@Override
	public FileSource[] listFiles(FileSourceProgress progress) throws IOException {
		return inside(super.listFiles(progress));
	}

	@Override
	public FileSource[] listFiles(FileSourceFilter filter) throws IOException {
		List<FileSource> ret = new ArrayList<>();
		for(FileSource f : listFiles()) {
			if( filter.accept(f) ) {
				ret.add(f);
			}
		}
		return ret.toArray(new FileSource[ret.size()]);
	}

	@Override
	public boolean createNewFile() throws IOException {
		writable();
		return super.createNewFile();
	}

	@Override
	public boolean delete() throws IOException {
		writable();
		notRoot();
		return super.delete();
	}

	@Override
	public boolean mkdir() throws IOException {
		writable();
		return super.mkdir();
	}

	@Override
	public boolean mkdirs() throws IOException {
		writable();
		return super.mkdirs();
	}

	private void sameFolder(FileSource dest) throws IOException {
		if( !(dest instanceof ConfinedFileSource) || ((ConfinedFileSource) dest).factory != factory ) {
			throw new IOException(path+": can only be moved within this folder");
		}
	}

	@Override
	public boolean renameTo(FileSource dest) throws IOException {
		writable();
		notRoot();
		sameFolder(dest);
		return super.renameTo(dest);
	}

	@Override
	public boolean renameTo(FileSource dest, boolean replaceExisting) throws IOException {
		writable();
		notRoot();
		sameFolder(dest);
		return super.renameTo(dest, replaceExisting);
	}

	@Override
	public OutputStream getOutputStream() throws IOException {
		return getOutputStream(false);
	}

	@Override
	public OutputStream getOutputStream(boolean append) throws IOException {
		writable();
		return factory.limited(super.getOutputStream(append), real(), append);
	}

	@Override
	public OutputStream getOutputStream(boolean append, StreamOptions options) throws IOException {
		writable();
		return factory.limited(super.getOutputStream(append, options), real(), append);
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		return guard(mode, super.getRandomAccessStream(mode));
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode, StreamOptions options) throws IOException {
		return guard(mode, super.getRandomAccessStream(mode, options));
	}

	/** a stream for writing is refused in a read only folder, and counted against the limit */
	private IRandomAccessStream guard(String mode, IRandomAccessStream stream) throws IOException {
		boolean writes = mode != null && mode.indexOf('w') >= 0;
		if( !writes ) {
			return stream;
		}
		try {
			writable();
		} catch (IOException e) {
			stream.close();
			throw e;
		}
		if( factory.quotaBytes() == 0 ) {
			return stream;
		}
		long used = factory.usedBytes();
		long [] written = {0};
		InvocationHandler h = (proxy, method, args) -> {
			String name = method.getName();
			if( name.startsWith("write") || name.equals("setLength") ) {
				long more = name.equals("setLength") ? (Long) args[0] : size(name, args);
				written[0] += more;
				factory.checkRoom(used, written[0]);
			}
			try {
				return method.invoke(stream, args);
			} catch (InvocationTargetException e) {
				throw e.getCause();
			}
		};
		return (IRandomAccessStream) Proxy.newProxyInstance(IRandomAccessStream.class.getClassLoader(),
				new Class<?>[] {IRandomAccessStream.class}, h);
	}

	/** the most bytes a write call adds (counted whole: overwriting counts too, which is safe) */
	private static long size(String name, Object [] args) {
		if( args == null || args.length == 0 ) {
			return 0;
		}
		Object first = args[0];
		if( first instanceof byte[] ) {
			return args.length == 3 ? (Integer) args[2] : ((byte[]) first).length;
		}
		if( first instanceof String ) {
			return ((String) first).length()*4L;
		}
		switch( name ) {
		case "writeLong":
		case "writeDouble":
			return 8;
		case "writeInt":
		case "writeFloat":
			return 4;
		case "writeShort":
		case "writeChar":
			return 2;
		default:
			return 1;
		}
	}

	@Override
	public boolean setLastModifiedTime(long time) throws IOException {
		writable();
		return super.setLastModifiedTime(time);
	}

	@Override
	public boolean setLastAccessTime(long time) throws IOException {
		writable();
		return super.setLastAccessTime(time);
	}

	@Override
	public boolean setCreateTime(long time) throws IOException {
		writable();
		return super.setCreateTime(time);
	}

	@Override
	public boolean setReadable(boolean b) throws IOException {
		writable();
		return super.setReadable(b);
	}

	@Override
	public boolean setWritable(boolean b) throws IOException {
		writable();
		return super.setWritable(b);
	}

	@Override
	public boolean setExecutable(boolean b, boolean ownerOnly) throws IOException {
		writable();
		return super.setExecutable(b, ownerOnly);
	}

	@Override
	public boolean setReadable(boolean b, boolean ownerOnly) throws IOException {
		writable();
		return super.setReadable(b, ownerOnly);
	}

	@Override
	public boolean setWritable(boolean b, boolean ownerOnly) throws IOException {
		writable();
		return super.setWritable(b, ownerOnly);
	}

	@Override
	public boolean setReadOnly() throws IOException {
		writable();
		return super.setReadOnly();
	}

	@Override
	public boolean setOwner(UserPrincipal owner) throws IOException {
		writable();
		return super.setOwner(owner);
	}

	@Override
	public boolean setGroup(GroupPrincipal group) throws IOException {
		writable();
		return super.setGroup(group);
	}
}
