/**
 * <PRE>
 * 
 * Copyright Tony Bringarder 1998, 2025 <A href="http://bringardner.com/tony">Tony Bringardner</A>
 * 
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
 *   
 *	@author Tony Bringardner   
 *
 *
 * ~version~V000.01.19-V000.01.07-V000.01.00-V000.00.01-V000.00.00-
 */
/*
 * Created on Dec 14, 2004
 *
 */
package us.bringardner.parley.files.memory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;


import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.FileSourceFilter;
import us.bringardner.parley.files.FileSourceProgress;
import us.bringardner.parley.files.FileSourceGroup;
import us.bringardner.parley.files.FileSourceRandomAccessStream;
import us.bringardner.parley.files.FileSourceUser;
import us.bringardner.parley.files.IRandomAccessStream;
import us.bringardner.parley.files.ISeekableInputStream;
import us.bringardner.parley.files.lock.FileSourceLock;
import us.bringardner.parley.files.lock.LockBackend;
import us.bringardner.parley.files.lock.LockManager;


/**
 * @author Tony Bringardner
 * Acts as a proxy to a File Object to expose the FileSource interface
 */
public class MemoryFileSource implements FileSource {

	private static final long serialVersionUID = 1L;

	public enum FileType {Undefined,Directory,File};

	boolean isRoot = false;
	private String name;
	private volatile FileType fileType=FileType.Undefined;

	private MemoryFileSourceFactory theCreator ;
	private FileSourceGroup group;
	private FileSourceUser owner;
	private volatile MemoryFileSource parent;
	/**
	 * For a symbolic link: the file it points to, which may not exist (a hard link leaves this
	 * null). Nodes are per path, so a link to a path that is deleted and made again follows it.
	 */
	volatile MemoryFileSource symlinkTarget;
	/** What a symbolic link says, exactly as given when it was made with text (null for one made to a file). */
	volatile String linkText;
	/**
	 * For a hard link: the node that holds the content this is one more name for. The names
	 * that point at a node that holds content are listed in {@link #hardLinks}.
	 */
	volatile MemoryFileSource hardTarget;
	private List<MemoryFileSource> hardLinks = new ArrayList<>();
	/** Children that exist (or have existing descendants / are links). Held strongly. */
	private Map<String,MemoryFileSource> kidsMap = new TreeMap<>();
	// extended attributes, shared by a node that takes over from a removed hard link or a renamed one; guarded by itself
	private Map<String,byte[]> xattrs = new TreeMap<>();
	/**
	 * Children that were only looked up (createFileSource on a path that doesn't
	 * exist). Held weakly so lookups don't grow the tree forever, while anyone
	 * still holding the object keeps getting the same instance for that path.
	 */
	private transient Map<String,WeakReference<MemoryFileSource>> placeholders;   // WeakReference isn't serializable
	private int placeholderPurgeAt = 64;
	// (the fields a file's state is kept in are volatile: one thread may change a file another reads)
	private volatile boolean canOwnerRead=true;
	private volatile boolean canOwnerWrite=true;
	/** as a file created with the usual umask: only directories start executable */
	private volatile boolean canExecute=false;
	private volatile boolean canGroupRead=true;
	private volatile boolean canGroupWrite=true;
	private volatile boolean canGroupExecute=true;
	private volatile boolean canOtherRead=true;
	private volatile boolean canOtherWrite=true;
	private volatile boolean canOtherExecute=true;
	private volatile byte[] data;
	private String cananicalPath;
	private volatile long lastAccessed=System.currentTimeMillis();
	private volatile long lastModified=System.currentTimeMillis();
	private volatile long createDate=System.currentTimeMillis();

	public MemoryFileSource(MemoryFileSource parent,String name,MemoryFileSourceFactory creator) {
		this.name = name;
		this.parent = parent;
		this.theCreator = creator;
		if( parent == null ) {
			fileType = FileType.Directory;
			canOwnerRead = canOwnerWrite = true;
			canExecute = true;
		}

	}

	private Map<String,WeakReference<MemoryFileSource>> placeholders() {
		if( placeholders == null ) {
			placeholders = new HashMap<>();
		}
		return placeholders;
	}

	/**
	 * All structural changes (the child maps, parent links, file data) are
	 * made while holding one lock per memory file system -- its factory --
	 * because an operation such as rename or delete touches several nodes.
	 * (Nothing was synchronized, so concurrent use could corrupt the tree.)
	 */
	private Object treeLock() {
		return theCreator != null ? theCreator : this;
	}

	MemoryFileSource getChildByName(String name) {
		synchronized (treeLock()) {
			MemoryFileSource ret = kidsMap.get(name);
			if( ret == null ) {
				WeakReference<MemoryFileSource> ref = placeholders().get(name);
				if( ref != null ) {
					ret = ref.get();
					if( ret == null ) {
						placeholders().remove(name);
					}
				}
			}
			return ret;
		}
	}

	/** As a file system does: a directory's modified time is when something was last added to it or taken out. */
	private void touchParent() {
		MemoryFileSource p = parent;
		if( p != null ) {
			p.lastModified = System.currentTimeMillis();
		}
	}

	/** This node is a link: a symbolic link (which may point at nothing), or one more name for a file. */
	private boolean isLinkEntry() {
		return symlinkTarget != null || hardTarget != null;
	}

	/** This node is in its directory's list: it exists, or it is a link. */
	private boolean isEntry() {
		return fileType != FileType.Undefined || isLinkEntry();
	}

	/** The child of this node with this name, made (as a lookup that doesn't exist) if it isn't there. */
	MemoryFileSource childNamed(String childName) {
		synchronized (treeLock()) {
			MemoryFileSource kid = getChildByName(childName);
			if( kid == null ) {
				kid = new MemoryFileSource(this, childName, theCreator);
				addChild(kid);
			}
			return kid;
		}
	}

	/**
	 * The node whose state answers for this one. For a symbolic link it is what it points to; for
	 * a hard link the node that holds the content; for a path below a linked directory the same
	 * path below the directory it links to. A node that is none of those answers for itself, and
	 * so does every node until the first link is made. (Such a node keeps its own path, name and
	 * place in its directory; only what is in the file, what it is and who may use it come from
	 * the resolved one.) A loop of links resolves to the node it started at, which doesn't exist.
	 */
	private MemoryFileSource resolve() {
		return resolve(0);
	}

	private MemoryFileSource resolve(int depth) {
		if( theCreator == null || !theCreator.hasLinks || depth > 40 ) {
			return this;
		}
		synchronized (treeLock()) {
			MemoryFileSource t = symlinkTarget;
			if( t != null ) {
				return t.resolve(depth+1);
			}
			t = hardTarget;
			if( t != null ) {
				return t;
			}
			if( parent == null ) {
				return this;
			}
			MemoryFileSource p = parent.resolve(depth+1);
			if( p == parent ) {
				return this;
			}
			return p.childNamed(name).resolve(depth+1);
		}
	}

	/**
	 * The node whose owner, group and times answer for this one (D78). A symbolic link answers
	 * for itself, as lstat does; everything else is as {@link #resolve()} (a hard link shares
	 * its file's attributes, and a path below a linked directory has its own node's).
	 */
	private MemoryFileSource attributeNode() {
		return symlinkTarget != null ? this : resolve();
	}

	/** Makes this a link to existing (see {@link MemoryFileSourceFactory#createLink}). */
	void makeLinkTo(MemoryFileSource existing, boolean hard) throws IOException {
		synchronized (treeLock()) {
			if( existing.treeLock() != treeLock() ) {
				throw new IOException("Can't link to a file in another memory file system: " + existing.getAbsolutePath());
			}
			if( theCreator != null ) {
				theCreator.hasLinks = true;
			}
			if( isRoot || parent == null || exists() || isLinkEntry() ) {
				throw new java.nio.file.FileAlreadyExistsException(getAbsolutePath());
			}
			if( !parent.isDirectory() ) {
				throw new java.nio.file.NoSuchFileException(getAbsolutePath());
			}
			if( hard ) {
				MemoryFileSource owner = existing.resolve();
				if( !owner.isFile() ) {
					throw new java.nio.file.NoSuchFileException(existing.getAbsolutePath());
				}
				hardTarget = owner;
				owner.hardLinks.add(this);
			} else {
				symlinkTarget = existing;
				// a link has its own times, from when it was made (D78)
				lastModified = lastAccessed = createDate = System.currentTimeMillis();
				// and its own mode, rwxrwxrwx as on Linux; reading and writing still follow the link
				canOwnerRead = canOwnerWrite = canExecute = true;
				canGroupRead = canGroupWrite = canGroupExecute = true;
				canOtherRead = canOtherWrite = canOtherExecute = true;
			}
			updateRetention();
			touchParent();
		}
	}

	/** Takes this link out of its directory: the file it points to, or shares, is untouched. */
	private void removeLinkEntry() {
		if( hardTarget != null ) {
			hardTarget.hardLinks.remove(this);
			hardTarget = null;
		}
		symlinkTarget = null;
		linkText = null;
		updateRetention();
	}

	/**
	 * Called when this node's content is going away (deleted or moved): if other names share
	 * it, the first of them takes it over, so the file outlives the name that held it.
	 */
	private void passContentToAHardLink() {
		if( hardLinks.isEmpty() ) {
			return;
		}
		MemoryFileSource heir = hardLinks.remove(0);
		heir.hardTarget = null;
		heir.data = data;
		heir.fileType = fileType;
		heir.canOwnerRead = canOwnerRead;
		heir.canOwnerWrite = canOwnerWrite;
		heir.canExecute = canExecute;
		heir.canGroupRead = canGroupRead;
		heir.canGroupWrite = canGroupWrite;
		heir.canGroupExecute = canGroupExecute;
		heir.canOtherRead = canOtherRead;
		heir.canOtherWrite = canOtherWrite;
		heir.canOtherExecute = canOtherExecute;
		heir.owner = owner;
		heir.xattrs = xattrs;
		heir.group = group;
		heir.lastModified = lastModified;
		heir.lastAccessed = lastAccessed;
		heir.createDate = createDate;
		for(MemoryFileSource other : hardLinks) {
			other.hardTarget = heir;
			heir.hardLinks.add(other);
		}
		hardLinks.clear();
		heir.updateRetention();
	}

	/** A node is kept in its parent's tree only if it exists, is a link, or has kept children. */
	private boolean shouldRetain() {
		return parent == null || isRoot || fileType != FileType.Undefined || isLinkEntry() || !kidsMap.isEmpty();
	}

	/**
	 * Move this node between the parent's strong (kidsMap) and weak (placeholders)
	 * maps after its state changed, and propagate up the tree.
	 */
	void updateRetention() {
		synchronized (treeLock()) {
			if( parent == null ) {
				return;
			}
			if( shouldRetain() ) {
				if( parent.kidsMap.get(name) != this ) {
					parent.kidsMap.put(name, this);
					parent.placeholders().remove(name);
					parent.updateRetention();
				}
			} else if( parent.kidsMap.get(name) == this ) {
				parent.kidsMap.remove(name);
				parent.addPlaceholder(this);
				parent.updateRetention();
			}
		}
	}

	private void addPlaceholder(MemoryFileSource kid) {
		placeholders().put(kid.getName(), new WeakReference<>(kid));
		if( placeholders().size() > placeholderPurgeAt ) {
			placeholders().values().removeIf(r -> r.get() == null);
			placeholderPurgeAt = Math.max(64, placeholders().size() * 2);
		}
	}

	/** Live placeholder children (for moving them on rename). */
	private List<MemoryFileSource> livePlaceholders() {
		List<MemoryFileSource> ret = new ArrayList<>();
		for(WeakReference<MemoryFileSource> ref : placeholders().values()) {
			MemoryFileSource kid = ref.get();
			if( kid != null ) {
				ret.add(kid);
			}
		}
		return ret;
	}

	/** True if this file is 'ancestor' or is somewhere below it. */
	private boolean isDescendantOf(MemoryFileSource ancestor) {
		for(MemoryFileSource f = this; f != null; f = f.parent) {
			if( f == ancestor ) {
				return true;
			}
		}
		return false;
	}

	/** Forget the cached path of this file and everything below it (after a move). */
	private void clearPathCache() {
		cananicalPath = null;
		for(MemoryFileSource kid : kidsMap.values()) {
			kid.clearPathCache();
		}
		for(MemoryFileSource kid : livePlaceholders()) {
			kid.clearPathCache();
		}
	}

	public FileType getFileType() {
		return fileType;
	}

	/* (non-Javadoc)
	 * @see java.lang.Comparable#compareTo(java.lang.Object)
	 */
	public int compareTo(Object o) {
		if (o instanceof FileSource) {
			int ret = getAbsolutePath().compareTo(((FileSource) o).getAbsolutePath());
			return ret != 0 ? ret : getClass().getName().compareTo(o.getClass().getName());
		}
		return getAbsolutePath().compareTo(String.valueOf(o));
	}

	
	/** As java.io.File: nothing can be read from, written to or run at a path that doesn't exist. */
	@Override
	public boolean canRead() throws IOException {
		return exists() && FileSource.super.canRead();
	}

	@Override
	public boolean canWrite() throws IOException {
		return exists() && FileSource.super.canWrite();
	}

	@Override
	public boolean canExecute() throws IOException {
		return exists() && FileSource.super.canExecute();
	}

	@Override
	public boolean canOwnerRead() throws IOException {
		return attributeNode().canOwnerRead;
	}

	@Override
	public boolean canOwnerWrite() throws IOException {
		return attributeNode().canOwnerWrite;
	}

	@Override
	public boolean canOwnerExecute() throws IOException {
		return attributeNode().canExecute;
	}

	@Override
	public boolean canGroupRead() throws IOException {
		return attributeNode().canGroupRead;
	}

	@Override
	public boolean canGroupWrite() throws IOException {
		return attributeNode().canGroupWrite;
	}
	@Override
	public boolean canGroupExecute() throws IOException {
		return attributeNode().canGroupExecute;
	}


	@Override
	public boolean canOtherRead() throws IOException {
		return attributeNode().canOtherRead;
	}

	@Override
	public boolean canOtherWrite() throws IOException {
		return attributeNode().canOtherWrite;
	}
	@Override
	public boolean canOtherExecute() throws IOException {
		return attributeNode().canOtherExecute;
	}


	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#createNewFile()
	 */
	/**
	 * Same failures as java.io.FileInputStream: a missing file, a directory or
	 * no read permission is a FileNotFoundException. (Reading a missing file
	 * used to return an empty stream, and permission problems threw
	 * IllegalAccessError, which is a java.lang.Error.)
	 */
	private void checkReadable() throws IOException {
		if( !exists() ) {
			throw new FileNotFoundException(getAbsolutePath()+" (No such file or directory)");
		}
		if( isDirectory() ) {
			throw new FileNotFoundException(getAbsolutePath()+" (Is a directory)");
		}
		if( !canRead() ) {
			throw new FileNotFoundException(getAbsolutePath()+" (Permission denied)");
		}
	}

	public boolean createNewFile() throws IOException {
		synchronized (treeLock()) {
			// Same contract as java.io.File.createNewFile(): false if it already
			// exists, IOException if the parent directory doesn't exist.
			if( isLinkEntry() ) {
				return false;   // a link (even one that points at nothing) is already there
			}
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.createNewFile();   // below a linked directory
			}
			if( exists() ) {
				return false;
			}
			if( parent == null || !parent.isDirectory() ) {
				throw new IOException("No such file or directory: "+getParent());
			}
			data = new byte[0];
			fileType = FileType.File;
			canOwnerRead = canOwnerWrite = true;
			canExecute = false;
			lastModified = lastAccessed = createDate = System.currentTimeMillis();
			updateRetention();
			touchParent();
			return true;
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#delete()
	 */
	public boolean delete() {
		synchronized (treeLock()) {
			// Same contract as java.io.File.delete(): false if it doesn't exist or
			// is a directory that isn't empty. (It used to always return true, never
			// unlinked the node and happily "deleted" non-empty directories.)
			if( isRoot || parent == null ) {
				return false;
			}
			if( isLinkEntry() ) {
				// deleting a link removes the link itself, never what it points to
				removeLinkEntry();
				touchParent();
				return true;
			}
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.delete();   // below a linked directory
			}
			if( !exists() ) {
				return false;
			}
			if( isDirectory() ) {
				for(MemoryFileSource kid : kidsMap.values()) {
					if( kid.isEntry() || !kid.kidsMap.isEmpty() ) {
						return false;   // not empty (a link in it counts)
					}
				}
				kidsMap.clear();
			}
			passContentToAHardLink();
			data = null;
			fileType = FileType.Undefined;
			updateRetention();
			touchParent();
			return true;
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#exists()
	 */
	public boolean exists() {
		return resolve().fileType != FileType.Undefined;
	}

	/**
	 * @return this file's own location: its parents' names and its name, with no links
	 * resolved. (This used to be getCanonicalPath(), which made a symbolic link's
	 * canonical path its own location instead of its target's.)
	 */
	private String lexicalPath() {
		synchronized (treeLock()) {
			if( cananicalPath == null ) {
				StringBuilder tmp = new StringBuilder();
				if( parent != null ) {
					tmp.append(parent.lexicalPath());
				} else {
					return "/";
				}
				tmp.append('/');
				if( (name.isEmpty() || !name.equals("/"))) {
					tmp.append(name);
				}
				cananicalPath = tmp.toString().trim();
				if( cananicalPath.startsWith("//")) {
					cananicalPath = cananicalPath.substring(1);
				}
			}
			return cananicalPath;
		}
	}

	/**
	 * The canonical path, as java.io.File defines it: a symbolic link resolves to its
	 * target (and a path through a linked directory to the target's path); a hard link
	 * is just another name, so it keeps its own path.
	 */
	public String getCanonicalPath() throws IOException {
		return canonicalPath(0);
	}

	private String canonicalPath(int depth) throws IOException {
		if( depth > 40 ) {
			throw new IOException("Too many levels of symbolic links: "+lexicalPath());
		}
		MemoryFileSource target = symlinkTarget;
		if( target != null && exists() ) {
			return target.canonicalPath(depth+1);
		}
		// (a link that leads nowhere is not resolved, and keeps its own name, as java.io.File's
		// canonical path does: the part that can be resolved is, and the rest is left as it is)
		if( parent == null ) {
			return "/";
		}
		String p = parent.canonicalPath(depth+1);
		String ret = (p.endsWith("/") ? p : p+"/") + ((name.isEmpty() || name.equals("/")) ? "" : name);
		return ret.startsWith("//") ? ret.substring(1) : ret;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getName()
	 */
	public String getName() {
		return name;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getParent()
	 */
	public String getParent() {
		// The parent's path, as java.io.File.getParent() returns. (It used to
		// return only the parent's name, e.g. "b" instead of "/a/b".)
		return parent == null ? null:parent.getAbsolutePath();
	}


	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getParentFile()
	 */
	public FileSource getParentFile() {		
		return parent;
	}



	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#isDirectory()
	 */
	public boolean isDirectory() {
		return resolve().fileType == FileType.Directory;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#isFile()
	 */
	public boolean isFile() {
		return resolve().fileType == FileType.File;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#length()
	 */
	public long length() {
		if( symlinkTarget != null ) {
			// a link's own length, the length of its text, as lstat has it (D78); reading
			// follows the link, see contentLength()
			return getLinkText().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
		}
		byte[] bytes = resolve().data;
		return bytes == null ? 0 : bytes.length;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#lastModified()
	 */
	public long lastModified() {
		// as java.io.File: 0 for a path that doesn't exist (the field is only a start value then)
		MemoryFileSource r = attributeNode();
		// a symbolic link has a time of its own, even one that points at nothing (D78)
		return r.fileType != FileType.Undefined || r.symlinkTarget != null ? r.lastModified : 0L;
	}

	/**
	 * What is in this directory: what exists, and the links (also those that point at nothing). A
	 * linked directory lists what is in the directory it links to, under its own path.
	 */
	private List<MemoryFileSource> entries() {
		MemoryFileSource r = resolve();
		List<MemoryFileSource> ret = new ArrayList<>();
		for(MemoryFileSource kid : r.kidsMap.values()) {
			if( kid.isEntry() ) {
				ret.add(r == this ? kid : childNamed(kid.getName()));
			}
		}
		return ret;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#listFiles()
	 */
	public FileSource[] listFiles() throws IOException {
		return listFiles((FileSourceFilter)null);
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#listFiles(us.bringardner.parley.files.FileSourceFilter)
	 */
	public FileSource[] listFiles(FileSourceFilter filter) throws IOException {
		synchronized (treeLock()) {
			// as java.io.File: null when this isn't a directory (missing, or a plain file)
			if( !isDirectory() ) {
				return null;
			}
			if( !canRead() ) {
				// was IllegalAccessError, a java.lang.Error that callers' catch (Exception) misses
				throw new AccessDeniedException(getAbsolutePath());
			}
			MemoryFileSource [] ret = null;
			ArrayList<MemoryFileSource> list = new ArrayList<MemoryFileSource>();

			for(MemoryFileSource file : entries() ) {
				if(filter==null || filter.accept(file)){
					list.add(file);
				}
			}

			ret = new MemoryFileSource[list.size()];

			for(int idx=0; idx < ret.length; idx++ ) {
				ret[idx] = (MemoryFileSource)list.get(idx);
			}

			return ret;
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#mkdir()
	 */
	public boolean mkdir()  {
		synchronized (treeLock()) {
			// as java.io.File: false if it already exists (this also reset an
			// existing directory's owner permissions)
			if( isLinkEntry() ) {
				return false;   // a link is already there, even one that points at nothing
			}
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.mkdir();   // below a linked directory
			}
			if( isFile() || isDirectory() ) {
				return false;
			}
			// a directory can only go in a directory (a plain file "exists" too)
			if(parent!=null && !parent.isDirectory()) {
				return false;
			}
			fileType = FileType.Directory;
			canOwnerRead = canOwnerWrite = true;
			canExecute = true;
			updateRetention();
			touchParent();

			return true;
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#mkdirs()
	 */
	public boolean mkdirs() throws IOException {
		synchronized (treeLock()) {
			// as java.io.File: true only if it was created (with any parents it needed); false when
			// there is already a directory, or a file, at the path
			if( exists() ) {
				return false;
			}
			return ensureDirectory();
		}
	}

	/** True if there is a directory at this path afterwards: it was there, or it and its parents were made. */
	private boolean ensureDirectory() throws IOException {
		synchronized (treeLock()) {
			if( isLinkEntry() ) {
				return isDirectory();
			}
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.ensureDirectory();
			}
			if( isDirectory() ) {
				return true;
			}
			if( exists() ) {
				// a file is in the way
				return false;
			}
			if( parent != null && !parent.ensureDirectory() ) {
				return false;
			}
			return mkdir();
		}
	}

	/**
	 * Memory: locks reach this JVM (PROCESS); create, mkdir and replace are atomic (the tree is
	 * locked for each); nothing is durable; operations are applied in one order.
	 * @since 1.1.0
	 */
	@Override
	public us.bringardner.parley.files.FileSourceCapabilities getCapabilities() {
		return us.bringardner.parley.files.FileSourceCapabilities.defaults(getLockScope()).withAtomicReplace(true)
				.withOrderedOperations(true);
	}

	/**
	 * With {@code replaceExisting}, the file already there is replaced while the tree is locked, so
	 * nobody sees it missing.
	 * @since 1.1.0
	 */
	@Override
	public boolean renameTo(FileSource dest, boolean replaceExisting) throws IOException {
		synchronized (treeLock()) {
			if( !isLinkEntry() ) {
				MemoryFileSource below = resolve();
				if( below != this ) {
					return below.renameTo(dest, replaceExisting); // below a linked directory
				}
			}
			if( replaceExisting && dest instanceof MemoryFileSource && dest.exists() && !dest.equals(this) ) {
				MemoryFileSource d = (MemoryFileSource) dest;
				// everything the rename needs is checked before the file there goes, so a rename that
				// can't happen (another memory file system, a link, no write permission) never
				// leaves the destination deleted
				if( d.theCreator != theCreator || isLinkEntry() || d.isLinkEntry() || isRoot || d.isRoot
						|| !canOwnerWrite() || d.isDescendantOf(this)
						|| dest.isDirectory() || !exists() || isDirectory() ) {
					return false;
				}
				if( d.hardLinks.isEmpty() ) {
					replaceInto(d);
					return true;
				}
				// other names share the file there: they keep the old content, so it goes as a name
				if( !dest.delete() ) {
					return false;
				}
			}
			return renameTo(dest);
		}
	}

	/**
	 * Replace the file {@code d} with this one in one step: {@code d} takes this file's content and
	 * attributes while it stays a file (a reader never finds it missing, even without the tree's
	 * lock), and this name goes. Under the tree lock; both are plain files of one tree.
	 */
	private void replaceInto(MemoryFileSource d) {
		d.data = data;
		d.canOwnerRead = canOwnerRead;
		d.canOwnerWrite = canOwnerWrite;
		d.canExecute = canExecute;
		d.canGroupRead = canGroupRead;
		d.canGroupWrite = canGroupWrite;
		d.canGroupExecute = canGroupExecute;
		d.canOtherRead = canOtherRead;
		d.canOtherWrite = canOtherWrite;
		d.canOtherExecute = canOtherExecute;
		d.group = group;
		d.lastModified = lastModified;
		d.lastAccessed = lastAccessed;
		d.createDate = createDate;
		d.owner = owner;
		d.xattrs = xattrs;
		for (MemoryFileSource other : hardLinks) {
			other.hardTarget = d;
			d.hardLinks.add(other);
		}
		hardLinks.clear();
		data = null;
		fileType = FileType.Undefined;
		canOwnerRead = canOwnerWrite = false;
		d.updateRetention();
		updateRetention();
		touchParent();
		d.touchParent();
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#renameTo(us.bringardner.parley.files.FileSource)
	 */
	@Override
	public boolean renameTo(FileSource dest) throws IOException {
		synchronized (treeLock()) {
			boolean ret = false;
			if( isLinkEntry() ) {
				return renameLinkEntry(dest);
			}
			MemoryFileSource below = resolve();
			if( below != this ) {
				return below.renameTo(dest);   // below a linked directory
			}
			if( exists() && !isRoot && dest != null && equals(dest) ) {
				// as java.io.File: renaming a file to itself is a success that changes nothing
				return true;
			}
			if( exists() && 
					!isRoot && 
					canOwnerWrite() )  {
				if (dest instanceof MemoryFileSource && ((MemoryFileSource) dest).theCreator == theCreator) {
					// (only within one memory file system; moving a node into another
					// factory's tree would leave it with the wrong factory and lock)
					MemoryFileSource newFile = (MemoryFileSource) dest;
					if( !newFile.exists() && !newFile.isLinkEntry() &&
							// as java.io.File: the directory it goes in has to be there (this made it)
							newFile.parent != null && newFile.parent.isDirectory() &&
							!equals(newFile) &&
							!newFile.isRoot &&
							!newFile.isDescendantOf(this) ) {

						newFile.data= data;
						newFile.canOwnerRead = canOwnerRead;
						newFile.canOwnerWrite = canOwnerWrite;
						newFile.canExecute = canExecute;
						newFile.canGroupRead = canGroupRead;
						newFile.canGroupWrite = canGroupWrite;
						newFile.canGroupExecute = canGroupExecute;
						newFile.canOtherRead = canOtherRead;
						newFile.canOtherWrite = canOtherWrite;
						newFile.canOtherExecute = canOtherExecute;
						newFile.fileType = fileType;
						newFile.group = group;
						newFile.lastModified = lastModified;
						newFile.lastAccessed = lastAccessed;
						newFile.createDate = createDate;
						newFile.owner = owner;
						newFile.xattrs = xattrs;
						newFile.isRoot = isRoot;

						// Move the children too (previously a renamed directory lost them).
						for(MemoryFileSource kid : kidsMap.values()) {
							kid.parent = newFile;
							kid.clearPathCache();
							newFile.kidsMap.put(kid.getName(), kid);
						}
						kidsMap.clear();
						for(MemoryFileSource kid : livePlaceholders()) {
							kid.parent = newFile;
							kid.clearPathCache();
							newFile.addPlaceholder(kid);
						}
						placeholders().clear();

						// other names for this file now share the new one
						for(MemoryFileSource other : hardLinks) {
							other.hardTarget = newFile;
							newFile.hardLinks.add(other);
						}
						hardLinks.clear();

						data = null;
						fileType = FileType.Undefined;
						canOwnerRead = canOwnerWrite = false;
						newFile.updateRetention();
						updateRetention();
						touchParent();
						newFile.touchParent();
						ret = true;

					}

				}
			}

			return ret; 
		}
	}

	/** Moves a link to another name; what it points at or shares is untouched. */
	private boolean renameLinkEntry(FileSource dest) {
		if( !(dest instanceof MemoryFileSource) ) {
			return false;
		}
		MemoryFileSource newFile = (MemoryFileSource) dest;
		if( newFile == this || equals(newFile) ) {
			return true;
		}
		if( newFile.treeLock() != treeLock() || newFile.isRoot || newFile.parent == null || newFile.exists()
				|| newFile.isLinkEntry() || !newFile.parent.isDirectory() ) {
			return false;
		}
		newFile.symlinkTarget = symlinkTarget;
		if( hardTarget != null ) {
			newFile.hardTarget = hardTarget;
			hardTarget.hardLinks.remove(this);
			hardTarget.hardLinks.add(newFile);
		}
		symlinkTarget = null;
		hardTarget = null;
		newFile.updateRetention();
		updateRetention();
		touchParent();
		newFile.touchParent();
		return true;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#setLastModified(long)
	 */
	public boolean setLastModifiedTime(long time) {
		// as java.io.File.setLastModified: false for a path that doesn't exist
		MemoryFileSource r = attributeNode();   // a symbolic link's own time (D78)
		if( r != this ) {
			return r.setLastModifiedTime(time);
		}
		if( symlinkTarget != null ) {
			lastModified = time;   // even a link that points at nothing
			return true;
		}
		if( !exists() ) {
			return false;
		}
		lastModified = time;
		return true;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#setReadOnly()
	 */
	public boolean setReadOnly() {
		// as java.io.File.setReadOnly: nobody can write it; false for a path that doesn't exist
		MemoryFileSource r = resolve();
		if( r != this ) {
			return r.setReadOnly();
		}
		if( !exists() ) {
			return false;
		}
		canOwnerWrite = canGroupWrite = canOtherWrite = false;
		return true;
	}


	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getInputStream()
	 */
	public InputStream getInputStream() throws IOException {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.getInputStream();
			}
			checkReadable();
			ByteArrayInputStream ret = new ByteArrayInputStream(data == null ? new byte[0] : data);
			lastAccessed = System.currentTimeMillis();

			return ret;
		}
	}

	/** A FileOutputStream doesn't make the directories above the file, and a file isn't one. */
	private void checkParentIsDirectory() throws FileNotFoundException {
		try {
			FileSource parent = getParentFile();
			if( parent != null && !parent.isDirectory() ) {
				throw new FileNotFoundException(getAbsolutePath() + " (No such file or directory)");
			}
		} catch (FileNotFoundException e) {
			throw e;
		} catch (IOException e) {
			throw new FileNotFoundException(getAbsolutePath() + " (" + e.getMessage() + ")");
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getOutputStream()
	 */
	public OutputStream getOutputStream() throws FileNotFoundException {
		synchronized (treeLock()) {
			checkParentIsDirectory();
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.getOutputStream();
			}
			if(fileType != FileType.Undefined &&  !canOwnerWrite ) {
				throw new FileNotFoundException(getAbsolutePath()+" (Permission denied)");
			}
			if( exists() && fileType==FileType.Directory) {
				throw new FileNotFoundException();
			}

			// the file shows what was written at each flush (as a FileOutputStream's file does at once)
			ByteArrayOutputStream ret = new ByteArrayOutputStream() {
				@Override
				public void flush() {
					synchronized (treeLock()) {
						data = super.toByteArray();
					}
				}

				@Override
				public void close() throws IOException {
					super.close();
					flush();
				}
			};
			boolean created = fileType == FileType.Undefined;
			fileType = FileType.File;
			canOwnerRead = canOwnerWrite = true;
			canExecute = false;
			updateRetention();
			lastAccessed = System.currentTimeMillis();
			lastModified = System.currentTimeMillis();
			if( created ) {
				touchParent();
			}

			return ret;
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getOutputStream(boolean)
	 */
	public OutputStream getOutputStream(boolean append) throws FileNotFoundException {
		if( !append ) {
			// as a FileOutputStream does: replace what is there
			return getOutputStream();
		}
		synchronized (treeLock()) {
			checkParentIsDirectory();
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.getOutputStream(true);
			}
			if( exists() && fileType==FileType.Directory) {
				throw new FileNotFoundException(getAbsolutePath()+" (Is a directory)");
			}
			if( fileType != FileType.Undefined && !canOwnerWrite ) {
				throw new FileNotFoundException(getAbsolutePath()+" (Permission denied)");
			}

			if( data == null ) {
				data = new byte[0];
				fileType = FileType.File;
				canOwnerRead = canOwnerWrite = true;
				canExecute = false;
				updateRetention();
				touchParent();
			}

			// buffer only the appended bytes (it used to be sized to the existing data)
			ByteArrayOutputStream ret = new ByteArrayOutputStream(256) {
				@Override
				public void close() throws IOException {
					super.close();
					flush();
				}

				/** Appends what was written since the last flush, so the file shows it. */
				@Override
				public synchronized void flush() {
					byte [] tmp = super.toByteArray();
					super.reset();
					synchronized (treeLock()) {
						if( tmp.length>0) {
							if( data.length == 0 ) {
								data = tmp;
							} else {
								byte [] tmp2 = Arrays.copyOf(data, data.length+tmp.length);
								System.arraycopy(tmp, 0, tmp2, data.length, tmp.length);
								data = tmp2;
							}
						}
					}
				}
			};
			lastAccessed = System.currentTimeMillis();
			lastModified = System.currentTimeMillis();
			return ret;
		}
	}



	public String toString() {
		return getAbsolutePath();
	}

	/** Return a Factory that can be used to create a factory of this type.
	 * @see us.bringardner.parley.files.FileSource#getFileSourceFactory()
	 */
	public FileSourceFactory getFileSourceFactory() {
		if( theCreator == null ){
			theCreator = new MemoryFileSourceFactory();
		}
		return theCreator;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#toURL()
	 */
	public URL toURL() throws MalformedURLException {
		URL ret = null;

		String path = null;

		try {
			// the file's own location (a symbolic link's URL is the link, not its target)
			path = getAbsolutePath();
		} catch (RuntimeException e) {
			throw new MalformedURLException("Can't get path");
		}
		// Include the factory's session id: without it, resolving the URL
		// created a brand-new, empty memory file system.
		MemoryFileSourceFactory factory = (MemoryFileSourceFactory) getFileSourceFactory();
		if( factory.getSessionId() < 0 ) {
			try {
				factory.connect();   // registers the session
			} catch (IOException e) {
				throw new MalformedURLException("Can't register memory file system session: "+e);
			}
		}
		ret = FileSourceFactory.newUrl(FileSourceFactory.FILE_SOURCE_PROTOCOL+":"+path
				+"?"+FileSourceFactory.QUERY_STRING_SOURCE_TYPE+"="+MemoryFileSourceFactory.FACTORY_ID
				+"&"+FileSourceFactory.QUERY_STRING_SESSION_ID+"="+factory.getSessionId());

		return ret;
	}

	//14th

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getChild(java.lang.String)
	 */
	public FileSource getChild(String path) throws IOException {
		String myPath = getAbsolutePath();
		return theCreator.createFileSource(myPath+(""+theCreator.getSeparatorChar())+path);
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getCreateDate()
	 */
	public long getCreateDate() {
		return createDate;
	}


	byte[] getData() {
		synchronized (treeLock()) {
			return data;
		}
	}

	void setData(byte[] data) {
		synchronized (treeLock()) {
			this.data = data;
		}
	}

	public static String getContentType(String name) {
		String ret = null;
		if( name !=null ) {
			int idx=name.lastIndexOf('.');
			if( idx > 0 ){
				String ext = name.substring(idx+1);
				ret = MemoryFileSourceFactory.getMimeType(ext);
			}
		}

		return ret;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getContentType()
	 */
	public String getContentType() {
		String ret = getContentType(getName());		 
		return ret;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#list()
	 */
	public String[] list() {
		synchronized (treeLock()) {
			// as java.io.File: null when this isn't a directory (missing, or a plain file)
			if( !isDirectory() ) {
				return null;
			}
			// Only list children that exist (same set as listFiles()).
			ArrayList<String> ret = new ArrayList<String>();
			for (MemoryFileSource kid : entries()) {
				ret.add(kid.getName());
			}

			return ret.toArray(new String[ret.size()]); 
		}
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#list(us.bringardner.parley.files.FileSourceFilter)
	 */
	public String[] list(FileSourceFilter filter) throws IOException {
		String [] ret = null;
		FileSource [] list = listFiles(filter);
		if( list != null ) {
			ret = new String[list.length];
			for(int idx=0; idx<ret.length; idx++ ) {
				ret[idx] = list[idx].getName();
			}
		}
		return ret;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getAbsolutePath()
	 */
	public String getAbsolutePath() {
		// The file's own location; a symbolic link is NOT resolved here
		return lexicalPath();
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getPath()
	 */
	public String getPath() {
		return getAbsolutePath();
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#isVersionSupported()
	 */
	public boolean isVersionSupported() {
		// No version support
		return false;
	}

	@Override
	public FileSourceUser getOwner() throws IOException {
		MemoryFileSource r = attributeNode();
		if(r.owner == null ) {
			r.owner = theCreator.whoAmI();
		}

		return r.owner;
	}

	@Override
	public FileSourceGroup getGroup() throws IOException {
		MemoryFileSource r = attributeNode();
		if( r.group == null ) {
			r.group = r.getOwner().getGroup(); 
			}
		return r.group;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getVersion()
	 */
	public long getVersion() {
		return 0;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getVersionDate()
	 */
	public long getVersionDate() {
		return lastModified();
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#setVersionDate()
	 */
	public boolean setVersionDate(long time) {
		return false;
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#setVersion(long, boolean)
	 */
	public boolean setVersion(long version, boolean saveChange) {
		return false; 
	}

	/* (non-Javadoc)
	 * @see us.bringardner.parley.files.FileSource#getMaxVersion()
	 */
	public long getMaxVersion() {

		return 0;
	}

	public InputStream getInputStream(long startingPos) throws IOException {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.getInputStream(startingPos);
			}
			// (This used to turn a missing file into an existing, empty one.)
			checkReadable();
			if( startingPos < 0 ) {
				throw new IOException("Negative starting position "+startingPos);
			}
			byte[] bytes = data == null ? new byte[0] : data;
			int start = (int) Math.min(startingPos, bytes.length);
			ByteArrayInputStream ret = new ByteArrayInputStream(bytes, start, bytes.length - start);
			lastAccessed = System.currentTimeMillis();

			return ret;
		}
	}

	@Override
	public boolean equals(Object obj) {
		boolean ret = false;
		if (obj instanceof MemoryFileSource) {			
			ret = getAbsolutePath().equals(((MemoryFileSource) obj).getAbsolutePath());			
		}
		return ret;
	}

	@Override
	public int hashCode() {
		// equals() compares absolute paths, so hash the same thing
		return getAbsolutePath().hashCode();
	}

	@Override
	public void dereferenceChilderen() {
		// Nothing to do.

	}

	@Override
	public void refresh() {
		// Nothing to do for local files

	}

	@Override
	public String getTitle() {
		return "Memory";
	}

	@Override
	public FileSource[] listFiles(FileSourceProgress progress) throws IOException {
		// this will be instantaneous so no need for progress monitor
		FileSource [] ret = listFiles();
		if( progress != null ) {
			progress.setProgress(progress.getMaximum());
		}
		return ret;
	}

	@Override
	public FileSource getLinkedTo() {
		return symlinkTarget;
	}

	@Override
	public java.nio.file.attribute.UserDefinedFileAttributeView getUserDefinedFileAttributeView() {
		if( !exists() ) {
			return null;
		}
		return new MemoryUserDefinedFileAttributeView(attributeNode().xattrs);
	}

	/** the user attributes of a memory file: a map the file shares with whatever takes over from it */
	private static class MemoryUserDefinedFileAttributeView implements java.nio.file.attribute.UserDefinedFileAttributeView {
		private final Map<String,byte[]> map;

		MemoryUserDefinedFileAttributeView(Map<String,byte[]> map) {
			this.map = map;
		}

		@Override
		public String name() {
			return "user";
		}

		@Override
		public List<String> list() {
			synchronized (map) {
				return new ArrayList<>(map.keySet());
			}
		}

		private byte[] value(String name) throws java.nio.file.FileSystemException {
			synchronized (map) {
				byte[] v = map.get(name);
				if( v == null ) {
					throw new java.nio.file.FileSystemException(name, null, "No such attribute");
				}
				return v;
			}
		}

		@Override
		public int size(String name) throws java.nio.file.FileSystemException {
			return value(name).length;
		}

		@Override
		public int read(String name, java.nio.ByteBuffer dst) throws java.nio.file.FileSystemException {
			byte[] v = value(name);
			if( dst.remaining() < v.length ) {
				throw new java.nio.file.FileSystemException(name, null, "The buffer is too small for the "+v.length+" bytes");
			}
			dst.put(v);
			return v.length;
		}

		@Override
		public int write(String name, java.nio.ByteBuffer src) {
			byte[] v = new byte[src.remaining()];
			src.get(v);
			synchronized (map) {
				map.put(name, v);
			}
			return v.length;
		}

		@Override
		public void delete(String name) throws java.nio.file.FileSystemException {
			synchronized (map) {
				if( map.remove(name) == null ) {
					throw new java.nio.file.FileSystemException(name, null, "No such attribute");
				}
			}
		}
	}

	@Override
	public String getLinkText() {
		MemoryFileSource t = symlinkTarget;
		if( t == null ) {
			return null;
		}
		String text = linkText;
		return text != null ? text : t.getAbsolutePath();
	}

	@Override
	public boolean isHidden() {
		return name.startsWith(".");
	}



	@Override
	public ISeekableInputStream getSeekableInputStream() throws IOException {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.getSeekableInputStream();
			}
			checkReadable();
			final byte[] snapshot = data == null ? new byte[0] : data;

			final MemoryFileSource owner = this;

			return new ISeekableInputStream() {
				long filePointer = 0;

				byte [] myData = Arrays.copyOf(snapshot, snapshot.length);
				@Override
				public void seek(long pos) throws IOException {
					// Same rules as RandomAccessFile: negative is an error, and seeking
					// at or past the end is allowed: the pointer is where it was put and
					// the next read returns -1.
					if( pos < 0 ) {
						throw new IOException("Negative seek offset");
					}
					filePointer = pos;
				}

				@Override
				public int read(byte[] data) throws IOException {

					return read(data, 0, data.length);
				}

				@Override
				public int read(byte[] data, int off, int len) throws IOException {
					Objects.checkFromIndexSize(off, len, data.length);
					if( len == 0 ) {
						return 0;
					}
					long available = myData.length - filePointer;
					if( available <= 0 ) {
						return -1;
					}
					int count = (int) Math.min(len, available);
					System.arraycopy(myData, (int) filePointer, data, off, count);
					filePointer += count;
					return count;
				}

				@Override
				public int read() throws IOException {
					int ret = -1;
					if( filePointer < myData.length) {
						ret = myData[(int) filePointer++] & 0xFF;  // unsigned, so bytes >= 0x80 aren't mistaken for EOF
					}
					return ret;
				}

				@Override
				public long length() throws IOException {

					return myData.length;
				}

				/**
				 * A view of this stream starting at the current file pointer.
				 * Reading from it advances this stream's pointer, and closing it
				 * closes this stream (same behavior as FileProxySeekableInputStream).
				 */
				@Override
				public InputStream getInputStream() throws IOException {
					final ISeekableInputStream seekable = this;
					return new InputStream() {
						@Override
						public int read() throws IOException {
							return seekable.read();
						}

						@Override
						public int read(byte[] b, int off, int len) throws IOException {
							return seekable.read(b, off, len);
						}

						@Override
						public long skip(long n) throws IOException {
							long remaining = Math.max(0, myData.length - filePointer);
							if( n <= 0 || remaining == 0 ) {
								return 0;
							}
							int skipped = (int) Math.min(n, remaining);
							filePointer += skipped;
							return skipped;
						}

						@Override
						public int available() {
							return (int) Math.max(0, myData.length - filePointer);
						}

						@Override
						public void close() throws IOException {
							seekable.close();
						}
					};
				}

				@Override
				public long getFilePointer() throws IOException {
					return filePointer;
				}

				@Override
				public FileSource getFile() throws IOException {
					return owner;
				}

				@Override
				public void close() throws IOException {
					filePointer = myData.length+1;				
				}
			};
		}
	}



	public void addChild(MemoryFileSource file) {
		synchronized (treeLock()) {
			addPlaceholder(file);
			file.updateRetention();
		}
	}

	// The java.io.File style setters: owner only unless ownerOnly is false, and false for a path
	// that doesn't exist. (setExecutable(b) used to ignore b, and the two-argument forms set the
	// group and other bits from a comparison, not from b.)

	@Override
	public boolean setExecutable(boolean b) {
		return setExecutable(b, true);
	}

	@Override
	public boolean setReadable(boolean b) {
		return setReadable(b, true);
	}

	@Override
	public boolean setWritable(boolean b) {
		return setWritable(b, true);
	}

	@Override
	public boolean setExecutable(boolean b, boolean ownerOnly) {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.setExecutable(b, ownerOnly);
			}
			if( !exists() ) {
				return false;
			}
			canExecute = b;
			if( !ownerOnly ) {
				canGroupExecute = b;
				canOtherExecute = b;
			}
			return true;
		}
	}

	@Override
	public boolean setReadable(boolean b, boolean ownerOnly) {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.setReadable(b, ownerOnly);
			}
			if( !exists() ) {
				return false;
			}
			canOwnerRead = b;
			if( !ownerOnly ) {
				canGroupRead = b;
				canOtherRead = b;
			}
			return true;
		}
	}

	@Override
	public boolean setWritable(boolean b, boolean ownerOnly) {
		synchronized (treeLock()) {
			MemoryFileSource r = resolve();
			if( r != this ) {
				return r.setWritable(b, ownerOnly);
			}
			if( !exists() ) {
				return false;
			}
			canOwnerWrite = b;
			if( !ownerOnly ) {
				canGroupWrite = b;
				canOtherWrite = b;
			}
			return true;
		}
	}

	@Override
	public boolean setOwnerReadable(boolean b) throws IOException {
		resolve().canOwnerRead = b;
		return true;
	}

	@Override
	public boolean setOtherWritable(boolean b) throws IOException {
		resolve().canOtherWrite = b;
		return true;
	}

	@Override
	public boolean setOwnerWritable(boolean b) throws IOException {
		resolve().canOwnerWrite = b;
		return true;
	}

	@Override
	public boolean setGroupExecutable(boolean b) throws IOException {
		resolve().canGroupExecute = b;
		return true;
	}
	@Override
	public boolean setGroupReadable(boolean b) throws IOException {
		resolve().canGroupRead = b;
		return true;
	}

	@Override
	public boolean setGroupWritable(boolean b) throws IOException {
		resolve().canGroupWrite = b;
		return true;
	}

	@Override
	public boolean setOtherExecutable(boolean b) throws IOException {
		resolve().canOtherExecute = b;
		return true;
	}
	@Override
	public boolean setOtherReadable(boolean b) throws IOException {
		resolve().canOtherRead = b;
		return true;
	}
	@Override
	public boolean setOwnerExecutable(boolean b) throws IOException {
		resolve().canExecute = b;
		return true;
	}

	@Override
	public long lastAccessTime() throws IOException {		
		return attributeNode().lastAccessed;
	}

	@Override
	public long creationTime() throws IOException {
		return attributeNode().createDate;
	}


	@Override
	public boolean setLastAccessTime(long time) throws IOException {
		attributeNode().lastAccessed = time;
		return true;
	}

	@Override
	public boolean setCreateTime(long time) throws IOException {
		attributeNode().createDate = time;
		return true;
	}

	/** The superuser, who may change owners and groups as root does on Unix (the user with id 0; not on Windows). */
	private static boolean isSuperuser(FileSourceUser me) {
		return !FileSourceFactory.isWindows() && me.getId() == 0;
	}

	/** Whether the user is in the group: the primary group counts as well as the others. */
	private static boolean isInGroup(FileSourceUser me, GroupPrincipal group) {
		GroupPrincipal primary = me.getGroup();
		return me.hasGroup(group.getName()) || primary != null && primary.getName() != null && primary.getName().equals(group.getName());
	}

	private boolean isOwnedBy(FileSourceUser me) throws IOException {
		UserPrincipal owner = getOwner();
		return owner != null && owner.getName() != null && owner.getName().equalsIgnoreCase(me.getName());
	}

	@Override
	public boolean setGroup(GroupPrincipal group1) throws IOException {
		boolean ret = false;
		if (group1 instanceof FileSourceGroup) {
			// as on Unix: only the superuser may give a file to any group; its owner may give it to a group the owner is in
			FileSourceUser me = getFileSourceFactory().whoAmI();
			GroupPrincipal now = getGroup();
			boolean same = now != null && now.getName() != null && now.getName().equals(group1.getName());
			if( !same && !isSuperuser(me) && !(isOwnedBy(me) && isInGroup(me, group1)) ) {
				return false;
			}
			// was also getOwner().setGroup(group), which changed the owner's
			// primary group, and so the group of every file it owns
			attributeNode().group = (FileSourceGroup) group1;
			ret = true;
		}
		
		return ret;
	}

	@Override
	public boolean setOwner(UserPrincipal owner1) throws IOException {
		boolean ret = false;
		if (owner1 instanceof FileSourceUser) {
			// as on Unix: only the superuser may give a file away
			FileSourceUser current = getOwner();
			boolean same = current != null && current.getName() != null && current.getName().equals(owner1.getName());
			if( !same && !isSuperuser(getFileSourceFactory().whoAmI()) ) {
				return false;
			}
			attributeNode().owner = (FileSourceUser) owner1;
			ret = true;
		}
		
		return ret;
	}

	@Override
	public IRandomAccessStream getRandomAccessStream(String mode) throws IOException {
		return new FileSourceRandomAccessStream(new MemoryRandomAccessIoController(resolve()), mode);
	}

	/**
	 * The default PROCESS locks, keyed by this file system instance: every
	 * MemoryFileSourceFactory is a separate file system with the same URL, and
	 * the same path in two of them is two different files.
	 * @since 1.1.0
	 */
	@Override
	public FileSourceLock tryLock(long position, long size, boolean shared) throws IOException {
		return LockManager.get().tryAcquire(this,
				"memory|" + ((MemoryFileSourceFactory) getFileSourceFactory()).lockId() + "|" + getCanonicalPath(),
				position, size, shared, LockBackend.inProcess());
	}

}
