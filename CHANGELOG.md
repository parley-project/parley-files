# Changelog

## parley-files 2.0.0 (unreleased)

### Added (2026-12-14: caching file system)

- **`CachingFileSourceFactory`** and **`CachingFileSource`** (package `cache`): a memory head in front of a folder of any file system, which becomes its top (`/`). It keeps the content of files (up to `maxFileBytes`, 4 MiB, and `maxCachedFiles`, 1,000, in parley-core's `ExpiringCache`, least recently used first) and the names in folders listed. In `writeMode` `through` a change reaches the backing folder before the call returns; in `behind` (the default) a written file waits in memory and is sent every `flushInterval` (1 s) by a daemon thread, once per file with its latest content, in the order the changes were made. A writer waits when more than `maxDirtyBytes` (64 MiB) wait. `sync()` on an output stream or on the factory sends everything and syncs it; `disConnect()` sends everything and ends the thread. A create, delete, rename, mkdir, random-access write stream or link first sends everything that waits. It assumes it is the only writer of the folder. Settings come from `CachingFileSourceFactory.of(folder, properties)`. A send that fails stays queued and is tried again after a delay that starts at `flushInterval` and doubles up to 60 seconds, logging a warning each time; after more than `flushRetryLimit` (10) failures in a row the cache stops for good: every later write, `sync()` and `disConnect()` throws the last error, and what waited stays in memory. `revalidate` (off by default) checks a kept file against the backing folder's length and last-modified time at most every `revalidateInterval` (5 s) and reads it again if it changed; a file that waits to be sent is never reloaded.

### Changed (2026-12-12: PrincipalCache uses the shared ExpiringCache)

- The cache of owner and group names by numeric id (FTP LIST, MLSD) now uses `us.bringardner.parley.core.cache.ExpiringCache`. A name is still reused for 60 seconds and at most 4,096 ids are kept for each kind, but when the limit is reached the id used least recently is dropped, where before every name was dropped at once and the next listing looked them all up again. The lifetime now uses the monotonic clock, so a change to the system time no longer shifts it. A name that is not found is still not kept.

### Added (2026-12-08: confined folders)

- **`ConfinedFileSourceFactory`** and **`ConfinedFileSource`** (package `tree`): a folder of any file system as a file system of its own. Its path is `/`; `..` never goes above it; a file or link in it whose real location is outside it can't be opened by name and is left out of listings; symbolic links can't be made in it; its temp directory is `/tmp` in the folder. Options: read only, and a size limit (the bytes under the folder, counted when a file is opened for writing and as it is written).

### Fixed (2026-12-09: confined folders)

- A `ConfinedFileSource` no longer gives out its real file. `getCanonicalFile()` returned the unconfined local file (with the server's real path), and `toPath()`, `toURI()` and `toURL()` named the real file. Now `getCanonicalFile()` is the same file at its path in the folder, `toPath()` and `toURI()` are over the confined file (so they stay in the folder and show only the folder's paths), and `toURL()` throws `MalformedURLException` (a URL names a file system by type and settings, which a folder's real top is not).

### Added (2026-12-08: saved connections)

- **`SavedConnections`** (package `browse`): connections saved by name, one properties file per connection in
  `~/.parley/fsh/connections` (the Java property `parley.fsh.connections.path` or the variable `FSH_CONNECTIONS` moves
  the folder). fsh's `connect -save` and `connect NAME` and the files viewer's Favorites share them. A secret is saved as
  a keychain reference or `@prompt:`, never as a value; an `Asker` is asked before anything is stored.
- **`RecentFile.of(id, settings, path)`** makes an entry from its parts.

### Added (2026-11-28: replacing a file's contents safely)

- **`FileSourceReplace`**: `replace(target, writer | bytes | source)` replaces a file's contents so a failure never
  leaves it half written. Where the file exists and its file system says `atomicReplace()`, the new contents go to a
  hidden file in the same folder, which gets the old file's permissions (`copyAccess`) and is renamed over it
  (`renameTo(dest, true)`); on any failure the hidden file is deleted and the old file is as it was. Otherwise the
  contents are written to the file itself. `isOneStep(target)` says which. Deciding whether the file may be replaced
  (locking it, checking nobody changed it) is left to the caller. For the editors (`edit`, Scribe), which each had their
  own copy of this.

### Added (2026-11-21: extended attributes, D101)

- **Extended attributes on `FileSource`**: one default method, `getUserDefinedFileAttributeView()`, which returns the
  JDK's own `java.nio.file.attribute.UserDefinedFileAttributeView` (`list`, `size`, `read`, `write`, `delete`) or null
  when the file can't keep them (the provider has nowhere to put them, the file system has none, the file isn't there
  or is a symbolic link), as `Files.getFileAttributeView` answers. Names are opaque text kept as given. Local files
  hand out the JDK's view (the `user.` namespace on Unix, alternate streams on Windows); the memory provider keeps them
  with the file (a rename takes them along); `DelegatingFileSource` passes the view on; and
  `Files.getFileAttributeView(path, UserDefinedFileAttributeView.class)` on a FileSource path gives it too. The NFS
  provider (parley-files-nfs) uses RFC 8276.

### Added (2026-11-21: local folders are watched by the operating system, D99)

- **`FileProxyFactory.newWatchService()`** gives a service that lists a local folder as soon as the operating system
  says it changed (inotify on Linux, ReadDirectoryChangesW on Windows), with a 30 second poll as a net under it; events,
  keys and `OVERFLOW` are those of the polling service. Where the JDK's own watch service only polls (macOS) the 2 second
  polling service is kept. `parley.files.watch.native=false` asks for polling. New `PollingWatchService.lookNow(folder)`
  (protected) for a service that is told of a change by something else.

### Changed (2026-11-21: threads from Parley, D96)

- The threads of `ProcessRunner` (the output readers), `CommandCredentialProvider` (the reader) and the delete-on-exit
  shutdown hook are made with parley-core's `NamedExecutors`, not `new Thread`. Names and daemon behavior are kept.

### Added (2026-11-21: watching a folder through java.nio.file, D98)

- **`FileSystem.newWatchService()` and `Path.register(...)` work** for a FileSource file system (they threw
  `UnsupportedOperationException`): a view of the factory's own `FileSourceFactory.newWatchService()`, so an
  `nfs://` folder is watched by its change attribute. `ENTRY_CREATE` and `ENTRY_DELETE` are reported, the context is
  the entry's name as a relative path; `ENTRY_MODIFY` is accepted and never reported (file content is not watched),
  and `ENTRY_MODIFY` alone is refused. Registering a folder twice with one service gives two keys.

### Added (2026-11-21: watching a folder, D94)

- **Watching a folder for entries added and removed**, as `java.nio.file.WatchService` does for a `Path`:
  `FileSourceFactory.newWatchService()` makes a `FileSourceWatchService`, `folder.register(service, kinds...)` returns a
  `FileSourceWatchKey`, and the service gives (`take()`, `poll()`) the keys that have `FileSourceWatchEvent`s. The kinds are
  `ENTRY_CREATE` and `ENTRY_DELETE` (a rename is both; `OVERFLOW` means look at the folder again). Only the folder's entries
  are told, not what is in a file.
- **`PollingWatchService`** (`us.bringardner.parley.files.watch`) is what every factory gives by default and
  `FileSourceWatchService.polling(Duration)` gives for any provider: one `NamedThreadFactory` thread lists each watched
  folder on an interval and compares names (so a coarse clock can't hide a change). The interval is the system property
  `parley.files.watch.pollInterval` in milliseconds (default 2000, at least 50). A provider overrides `newWatchService()`
  to do better, or subclasses `PollingWatchService` and overrides `changeStamp(folder)` so a folder is listed only when
  a cheap stamp (a change counter) moves.

### Changed (2026-11-14: DelegatingFileSource passes through with no tree)

- **`DelegatingFileSource` moves to `us.bringardner.parley.files`** (from `tree`), next to
  `FileSource`, and is no longer final: subclasses override only what they change.
- **With no tree it passes everything through**: `new DelegatingFileSource(file)` answers its
  path, name, parent and children from `file`, as it does everything else. In a tree it is what it
  was (the tree's path, parent and children).
- **`FileSourceTree`** (new) is what a `DelegatingFileSource` asks its tree. `VirtualFileSourceFactory`
  gives its own privately, so none of its methods became public.

### Changed (2026-11-14: TreeFile is DelegatingFileSource)

- **`tree.TreeFile` is renamed `tree.DelegatingFileSource`**, with no change in behavior: it is the
  FileSource that sits between a caller and another FileSource. Code that names `TreeFile`
  (`TreeFile.unwrap`, `instanceof TreeFile`) uses `DelegatingFileSource` instead. It is to move to
  `us.bringardner.parley.files` once its path handling no longer depends on the tree.

### Changed (2026-11-10: logging through System.Logger, To-Do 19.5)

- **Logging through `System.Logger`** (parley-core): `fileproxy.LocalLocks` logs through a
  `LogHelper`; `FileSourceFactory` logs with `logWarn` instead of its helper's ILogger.

### Changed (2026-11-08: logging through ILogger, To-Do 19.1 and 19.2)

- **Logging goes through parley-core's ILogger**: `LockManager` is a `BaseObject` now, and `LocalLocks`
  logs through `BaseObject.findLogger`; neither uses java.util.logging directly any more, so their
  messages go to whichever ILogger `parley.core.logger` picks, like the rest of Parley.

### Changed (needs a configuration change)

- **A connection setting can be a duration** (To-Do 2.19): `ConnectionSetting.duration(key, label)`, `Kind.DURATION`,
  checked as parley-core's durations (`30s`, `500ms`); forms show it as text.
- **The credential providers' settings can differ per caller** (To-Do 2.19): `parley.credentials.cmd.enabled`,
  `parley.credentials.cmd.timeout` (now a duration, `10s`) and `parley.credentials.keyStore` take the caller's id
  after `parley.credentials.` to set one caller's value, the nearest one set winning: `parley.credentials.sftp.keyStore`,
  `parley.credentials.smtp.cmd.enabled`. The id is the `CredentialRequest`'s factory id (`sftp`, `jdbc`) or module id
  (`smtp`, `acl.jdbc`); see `CredentialSettings`. A keystore set for one caller is where its secrets are read, stored,
  removed and listed: `Credentials.store` and `remove`, and a provider's `store`, `remove` and `list`, take the
  same `CredentialRequest` as `resolve` (without one, every caller's place).
- **Property names** (Parley 2.0.0; the old names are no longer read): `FileSource.default` is
  `parley.files.defaultFactory` (`FileSourceFactory.PROP_DEFAULT_FACTORY`), `parley.credentials.keystore` is
  `parley.credentials.keyStore` (`parley.credentials.cmd.enabled` and `cmd.timeout` keep their names), and `GroupSid` / `OtherSid` are `parley.files.windows.groupSid` /
  `parley.files.windows.otherSid`.
- **Connection settings come only from the connection, never from the JVM's system properties.**
  The old colon form of a `filesource:` URL (`filesource:TYPE:FILE:KEY=VALUE`, used when a URL had no
  query string) is gone, with `FileSourceURLConnection.connect1()`: it filled every connection key
  the URL left out from the system properties, so a bare `-Dhost=...` or `-Dpassword=...` reached
  every connection in the JVM. The one form is `filesource:PATH?sourcetype=TYPE&KEY=VALUE...`; a
  `filesource:` URL without a query string fails with `MalformedURLException`. And
  `CommandLinePropertyEditor.editProperties` no longer starts a value from the system property
  `<name>.<key>`, only from `<name>.<key>` in the properties it is given.

### Added

- **`FileSource.of(...)` and `toFile()`, for converting code from java.io.File** (To-Do 18.1, 18.9), named after
  `Path.of`: `of(String)` (a `filesource:` URL or a path on the default factory), `of(String parent, String child)`,
  `of(FileSource parent, String child)` (a null parent means the child alone, as `File`), `of(URI)` (`filesource:` or
  `file:`) and `of(java.io.File)` (a FileProxy on the shared local factory). `toFile()` goes back: the file for a
  FileProxy, `UnsupportedOperationException` elsewhere (as `Path.toFile()`). Unlike `File`'s constructors, these
  throw `IOException`, since naming a file may connect to its file system.
- **`FileSourceFactory.resolve(String)`** (To-Do 18.4): a setting's value as a file, either a `filesource:` URL (in
  any case) or a path on this factory, connected first if needed. A URL's query is kept out of its exceptions'
  messages; `FileSourceFactory.isUrl` and `safe` are public for callers that report a value.
- **The settings this module reads are listed** in `META-INF/parley/settings.list`, so a Parley server's
  start-up check (parley-net's `KnownSettings`, To-Do 2.16) knows them and warns only about a setting
  nothing reads. parley-net's KnownSettingsTest checks the list has every name the code here spells out.
- **`us.bringardner.parley.files.tree`: a file tree with file systems connected in it at paths**
  (`VirtualFileSourceFactory`, `TreeFile`, `LocalFiles`), moved here from fsh so the console
  browser (pfv) has the same tree as fsh's shell. A connection is listed in the folder it's in,
  its files' paths and parents are the tree's, and the tree's table of connections is replaced,
  never changed, so readers never lock. `TreeTest`.
- File systems and credential stores in **plugin jars** (parley-core's `Plugins`): `FileSourceFactory`
  and `Credentials` look up their providers through the plugins' class loader, and look again
  once an application has loaded its plugins, so a factory such as parley-files-sftp's works when
  its jar is in a plugin folder.

## parley-files 1.1.0 (unreleased)

Locking, added without changing anything that exists: code written for 1.0.0 compiles and behaves the same,
apart from where a new memory file system starts (see Changed).

### Added

- **A random access controller can check the file itself when it opens it**
  (`IRandomAccessIoController.checksAccessOnOpen()`, default false). When it says so, `FileSourceRandomAccessStream`
  checks only the mode, not `canRead()`/`canWrite()` again: over a remote protocol those are guessed from the
  listing's owner and permission bits, and refused files the server lets the user write (an FTP login that isn't the
  owner the listing shows). `AbstractRandomAccessStream` has a constructor that takes whether to check.
- **Capabilities.** `FileSource.getCapabilities()` says what a file system can guarantee: its lock scope,
  whether `createNewFile()`, `mkdir()` and replace are atomic, whether `sync()` is durable, whether its
  operations are applied in one order (`FileSourceCapabilities`). A file system that declares nothing gets
  `FileSourceCapabilities.defaults(lockScope)`: what the FileSource contract requires. Local files and the
  memory file system declare theirs; the README has every Parley factory's.
- **`renameTo(dest, replaceExisting)`**: rename over an existing file. One atomic step on local files (the
  operating system's rename) and in memory; elsewhere, by default, `dest` is moved aside, the file renamed, and the old one deleted (put back if
  the rename fails).
  `renameTo(dest)` still never replaces anything.
- **Locks on any path**, shaped like NIO's `FileChannel.lock()` and `FileLock`. `FileSource` has seven
  new default methods: `tryLock()`, `tryLock(boolean shared)`, `tryLock(position, size, shared)`,
  `lock()`, `lock(boolean shared)`, `lock(position, size, shared)` and `getLockScope()`. A lock covers a
  region of the file (`FileSourceLock.position()`, `size()`, `overlaps()`); the methods without one
  lock the whole file, and a size of zero means to the end. As with NIO, a lock is held on behalf of
  the whole JVM (a region overlapping one this JVM holds, or one another of its threads waits for in
  `lock`, throws `OverlappingFileLockException`; regions
  that don't overlap are held side by side), shared regions may overlap across processes, only an existing file or directory can be locked
  (`FileNotFoundException` otherwise), `lock` waits for other processes and can be interrupted
  (`FileLockInterruptionException`), and a lock lasts until it is released. See the new package
  `us.bringardner.parley.files.lock` (`FileSourceLock`, `LockScope`, `LockManager`, `LockBackend`) and
  the README's "Locking" section.
- **`FileChannel` on FileSource paths.** `FileChannel.open(path, ...)` on a FileSource path (the NIO
  provider's `newFileChannel`, which used to throw `UnsupportedOperationException`) gives a `FileChannel`
  whose `lock()` and `tryLock()` are the FileSource's locks, as `FileLock`s, so NIO locking code runs
  unchanged, regions included; closing the channel releases its locks. For a local file the channel's
  I/O is a real JDK `FileChannel`, so `map()` is a real memory map and `force()` syncs to the disk;
  elsewhere `map()` maps a local copy of the region in `READ_ONLY` and `PRIVATE` modes (`READ_WRITE`
  throws `UnsupportedOperationException`: a copy can't write back), and `force()` calls `Syncable.sync()`.
- **`Syncable`**: a stream that can make its writes durable (`sync()`: flush, then as `fsync`).
  `IRandomAccessStream` is Syncable (by default it does nothing more), and so are the local random access
  stream (it syncs the file) and the memory file system's (it saves); `IRandomAccessIoController.sync()`
  is the hook under it. Local output streams are still `FileOutputStream`s, and `Syncable` (`fsync`).
- Each factory's class documentation and README say how far its locks reach, whether `createNewFile()`
  is atomic, and what `map()` and `force()` do there; the README's "Locking" section has them side by side.
- Every FileSource gets `PROCESS` locks (this JVM only) from the defaults.
- Local files (`FileProxy`) have `HOST` locks: every process on the machine that uses the same lock directory.
  The `parley.files.lockDirectory` system property (`FileProxyFactory.LOCK_DIRECTORY_PROPERTY`), when set, is
  the lock directory for every path; otherwise a `.parley-locks` directory in or above the locked path
  (`FileProxyFactory.LOCK_DIRECTORY_NAME`), or `parley-locks-<user>` in the system temp directory, created
  private to the user, with a warning the first time it is used (processes run as other users don't see
  those locks). Lock files are empty, never deleted, and opened without following symbolic links. A lock
  is on the file, not its name: lock files are named by the file's key (device and inode) where the
  system has one (Linux, macOS), so hard links and other spellings of one file are one file to the lock
  and a renamed file keeps its locks; Windows, without file keys, goes by the canonical path. Hard links in
  trees with their own `.parley-locks` are different files to the lock unless the property is set.
- In-memory file systems lock per factory instance: the same path in two memory file systems is two files.
- Tests jar: `AbstractLockTests`, the lock contract for every implementation, with a second-JVM worker
  (`LockWorker`) for the cross-process cases; `MemoryLockTests` and `LocalLockTests` run it here.

### Changed (no code change needed)

- **The memory file system starts at its root** (`/`), and its title is "Memory". It started at the JVM's working
  directory, a local path it doesn't have, so a browser opened there showed an empty folder with a local-looking
  path; and its title was "Local". A relative path is now under `/`.
- The memory file system's output streams show what was written at each `flush()`, as a local
  file does at once; before, nothing showed until the stream was closed.

- **Contract: `createNewFile()` and `mkdir()` must be atomic.** Their documentation now says so: of
  several callers (threads, processes, machines) racing to create one path, exactly one is told `true`
  and the others `false`, never an exception for having lost. Code that coordinates through files
  depends on it. `FileLikeBehaviorTests` checks it for every implementation (`createNewFileIsAtomic()`
  lets one that can't, FTP, say so).

- `FileProxy.getInputStream()` opens the file through NIO (`Files.newInputStream`). On Windows the
  file can now be renamed or deleted while it is being read, as on other systems, so a reader can't
  make a writer's commit fail. A missing file is still a `FileNotFoundException`. A named pipe or
  device (anything that isn't a regular file) is still read with a `FileInputStream`, in order only,
  since NIO's stream fails on a pipe ("Illegal seek"); fsh's process substitution reads one.

## parley-files 1.0.0 (2026-10-16)

BjlFileSystem is now **parley-files**, part of the Parley library family. The code is the same as
BjlFileSystem 1.0.2-SNAPSHOT; only names changed. As a new artifact it starts again at 1.0.0.

### Changed (needs a code change)

- `FileSourceFactory.getSeperatorChar()` and `getPathSeperatorChar()` are now
  `getSeparatorChar()` and `getPathSeparatorChar()` (spelling); file systems implement the new names.
- `browse.RecentFile`'s fields are private: use `getId()`, `getProperties()`, `getPath()` and
  `isLocal()` instead of `id`, `prop`, `path` and `isLocal`.
- `FileSourcePrinciple` is now `FileSourcePrincipal`, and `FileSourceURLConnction` is now
  `FileSourceURLConnection` (spelling).
- Maven coordinates: `us.bringardner:bjl_file_system` is now `us.bringardner.parley:parley-files`.
- Packages: `us.bringardner.io.filesource` (and `.fileproxy`, `.memory`, `.java.file`) is now
  `us.bringardner.parley.files`.
- The shared test suite (the `tests` jar) moves from `us.bringardner.io.filesource.test` to
  `us.bringardner.parley.files.test`.
- The shared test suite works in a folder under the system temp directory instead of `target/`:
  `FileSourceTestSupport.scratchDir(name)` gives a folder for the run (kept afterwards, and printed),
  and `testFilesDir(MyTest.class)` finds the project's `TestFiles`, so the tests don't depend on the
  working directory. `FileLikeBehaviorTests.newTargetDirectory` makes its folders there too.
- `ServiceLoader` registrations: implementations must register in
  `META-INF/services/us.bringardner.parley.files.FileSourceFactory`.
- Module name (`Automatic-Module-Name`): `us.bringardner.parley.files` (none was set before).
- Property names that start with a class name change with the package.
- Dependencies: `bjl_core` and `bjl_io` are now `parley-core` and `parley-io`.
- The Swing user interface is a separate module, **parley-files-swing**, in the package
  `us.bringardner.parley.files.swing`, so parley-files no longer needs Swing or
  `us.bringardner:bringardner-swing-widgets`. It holds `FileSourceChooserDialog`, `ConnectionSettingsPanel`,
  `FactoryPropertiesDialog`, `RecentFileMenu`, `BackupDialog`, `FileSourceExamineDialog`,
  `FileSourceTransferable` and `ProgressMonitorProgress`. Add a dependency on parley-files-swing
  and change the imports.
- `FileSourceChooserDialog.copyInto` is now `us.bringardner.parley.files.browse.FileCopy.copyInto`,
  so any UI can use it.
- The `filesource:` URL handler moves to `us.bringardner.parley.files.filesource.Handler`. The JDK
  finds URL handlers as `<prefix>.<protocol>.Handler`, so it has to live in a package named
  `filesource`; one prefix, `us.bringardner.parley.files`, now finds it and the per-factory handlers
  (`memory:`, `fileproxy:`). `FileSourceFactory.getAllHandlerPkgs()` returns just that prefix.
- The `filesource:` URL scheme and the `java.nio.file` provider are unchanged.
- Factories no longer supply Swing panels. `FileSourceFactory.getEditPropertiesComponent()` (which
  returned a `java.awt.Component`) is gone; factories describe their connection settings with
  `getConnectionSettings()` (a list of `ConnectionSetting`: key, label, kind such as text, secret,
  number, choice or local file, default, required, advanced, and when it applies) and check values
  with `validateConnection(Properties)`. The default describes `getConnectProperties()` as before.
  `ConnectionSettings` has the shared logic (defaults, which settings apply, validation, the values to
  connect with), so Swing, JavaFX and terminal UIs behave the same.
- `PropertyPanel` is replaced by `ConnectionSettingsPanel`, a Swing form drawn from any factory's
  settings. `FactoryPropertiesDialog` uses it, checks the values before connecting, shows its messages
  on the event thread, and `showDialog(factory)` now edits the factory it's given (it used to start
  with the first registered one).
- `FileSource.listFiles(javax.swing.ProgressMonitor)` is now `listFiles(FileSourceProgress)`, so
  `FileSource` and the factories don't depend on Swing. `ProgressMonitorProgress` adapts a Swing
  `ProgressMonitor`; it's built on swing-widgets' `ProgressMonitorUpdater`. The memory file system's version no longer fails when given `null`.
- `CommandLinePropertyEditor` asks for the settings that apply, with their labels and choices, never
  shows a secret's value, and doesn't accept invalid values.
- `Terminal`, the interactive file shell, is gone: an application doesn't belong in the library.
  Use [fsh](https://github.com/parley-project/parley-fsh), a full shell for any parley-files file
  system, or [parley-files-console](https://github.com/parley-project/parley-files-console).
- New package `us.bringardner.parley.files.browse`, the UI-free part of a file chooser or browser,
  shared by Swing and JavaFX UIs: `FileEntry` (a file's details, read once, so a view doesn't ask a
  remote file system on every repaint), `DirectoryListing` (listing with progress and cancel, sort
  orders, hidden files, which entries can be picked for a `SelectionMode` and filter, a directory's
  ancestors) and `NavigationHistory` (back and forward). parley-files-fx is built on it.
- `browse.RecentFile`: an entry in a recent files list, the UI-free part of parley-files-swing's and
  parley-files-fx's `RecentFileMenu`: the saved form (secret values never saved), asking for
  secrets and connecting (`open`, or `fillMissingSecrets` then `getFile` for a UI that connects in
  the background), the label, dropping local files that are gone, and migrating the encrypted list
  1.0.1 and earlier saved (`migrateLegacyList`). It was `RecentFileMenu.ListEntry`.

### Added: a FileSource acts like a java.io.File

A FileSource is meant to look and act like a `java.io.File` (and its random access like a
`RandomAccessFile`): it can have more, never less. `FileLikeBehaviorTests`, in the tests jar, runs the same
cases on a `java.io.File` and on a backend and fails on any difference. A backend extends it and gives a
tree to work in (`newTree()`, `sourceFor(path)`); hooks say what a backend can't do:
`permissionsOfExistingPathsAreComparable()`, `supportsSymbolicLinks()`, `supportsHardLinks()`,
`supportsRandomAccess()`, `supportsSeekableInputStream()`, `modifiedTimeResolutionMillis()` and
`knownDifferences()` (which prints, and doesn't fail, a difference that hasn't been fixed yet; keep it empty).

It covers: the answers for a missing path, a file and a directory; create, `mkdir`, `mkdirs`, `delete`,
`renameTo` (also onto something, onto itself, a missing parent); names and unusual names and the ways of
writing a path; modified times; permissions and their setters; opening streams on what can't be opened;
create, truncate and append; reads at the end; two readers at once; a file kept across changes made by
another handle; links (symbolic, hard, dangling, through a linked directory) against `java.nio.file.Files`;
`getCanonicalPath()` of links; random access and the seekable stream against `RandomAccessFile`; `listFiles`
and `list` with a filter; 15 file sizes around the usual block sizes; and the content type.
FileProxy, the memory file system, FTP, SFTP (three libraries) and JDBC all pass it.

### Added: stream options

- `StreamOption<T>` and `StreamOptions`: a typed, immutable set of what a stream is opened with. The two
  every file system knows are `StreamOption.BUFFER_SIZE` and `StreamOption.CHUNK_SIZE`; a backend adds its
  own (declare a key as a public constant). `FileSource.getStreamDefaults()` says what a stream gets when no
  options are given, `supportedStreamOptions()` which keys mean something to the backend, and the new
  overloads `getInputStream(StreamOptions)`, `getInputStream(long, StreamOptions)`,
  `getOutputStream(boolean, StreamOptions)`, `getRandomAccessStream(String, StreamOptions)` and
  `getSeekableInputStream(StreamOptions)` take them. A source that doesn't know a key ignores it, so the
  defaults call the plain methods and existing implementations keep working.
- The sizes belong to a stream, not to a file or a connection: they are given when the stream is opened.

### Added: copying

- `FileSourceCopy`: `blockSizeFor(from, to)` (the larger of what the two sources say they want, within 8 KB
  and 1 MB, 64 KB when neither says), `optionsFor(block)` and `copy(from, to)`. The terminal `cp`, the
  `java.nio.file` provider's `copy` and `FileCopy.copyInto` use it; they used fixed 10 KB loops and
  `transferTo`. A copy loop that must pause or cancel keeps its own loop and takes the size and options here.

### Added: a handle that was kept sees changes

- `FileSourceFactory.getChangeCount()` and `noteChange()`: a number that goes up each time something is
  changed through the factory. A FileSource that remembers what it was told (attributes, a listing)
  compares it with what it saw and asks again when it differs, so a handle kept across a change behaves
  like a `java.io.File` made before it. A change made by someone else is seen when the remembered answer
  expires, as each backend configures.

### Added: MIME types

- The extension table grew from 7 entries to about 75 (text, web, images, documents, archives, audio, video,
  fonts, mail). The extension is matched without regard to case (`IMG_0001.JPG`), and a leading dot is accepted.

### Changed (API and behavior)

- `FileSourcePath.register(WatchService, ...)` throws `UnsupportedOperationException`, as
  `java.nio.file.Path` requires when watching isn't supported (it returned null).
- `FileSourceFactory.getType(String)` is now `getMimeType(String)`, the counterpart of `addMimeType`.
  `addMimeType` throws `IllegalArgumentException` for a missing extension or type (it was a
  `NullPointerException` from the map).
- `FileSource` equality: two FileSources for the same path of the same file system are `equal` and have the
  same `hashCode`, and order by path (`equals`, `hashCode` and `compareTo` are documented on `FileSource`).
- `FileProxy.renameTo` returns false when the file system refuses, as `java.io.File.renameTo` does; it
  threw.
- `FileSource.getContentType()` is the type for the name's extension, or null when there isn't one or it
  isn't in the table, in every backend (JDBC answered an empty string).

### Changed (the memory file system, in the way of java.io.File)

- `mkdirs()` is false for what is already there; `list()` and `listFiles()` are null for something that
  isn't a directory; `canRead`, `canWrite` and `canExecute` are false and `lastModified` is 0 for a path that
  doesn't exist; `renameTo` onto itself is true and into a missing directory is false.
- The permission setters are false for a path that doesn't exist, `setReadOnly` clears the write bits, the
  two argument forms set the group and other bits from the flag, and a new file isn't executable.
- Opening an output stream below a directory that doesn't exist, or below a file, throws
  `FileNotFoundException` (the file used to be made); `getOutputStream(false)` replaces the content (it
  appended).
- Links are real: a link looks up by its own path and answers for what it leads to, also below a linked
  directory; a hard link shares the content and outlives the name that held it; a directory with a link in
  it isn't empty. A link that leads nowhere keeps its own name as its canonical path.
- A directory's modified time changes when something is added to it or taken out.
- The seekable stream keeps the pointer where it was put after a seek past the end (reads return -1).

### Changed (FileProxy)

- A symbolic link has the permissions of what it leads to, as `java.io.File` and `chmod` see them. They
  were the link's own (`rwxr-xr-x` whatever the file is), and setting one bit wrote the link's bits onto the
  file.

### Changed (Windows)

- `WindowsPermissionManager`: the "other" group defaults to `Everyone` (it was `Other`, which is not a
  Windows group, so every other-permission check threw `UserPrincipalNotFoundException`). A group that
  can't be found now answers "not allowed" instead of throwing. Set the `OtherSid` system property for a
  localized name.
- Creating a symbolic link without the Windows privilege (no Developer Mode, not elevated) throws
  `SymbolicLinkSupport.SymbolicLinkPrivilegeException`, a `FileSystemException` that says what to do. It
  was the bare "A required privilege is not held by the client".

### Added

- `SymbolicLinkSupport.isAvailable()` and `isAvailableIn(Path)`: whether this process can create symbolic
  links. See the README, "Symbolic links on Windows".
- The symbolic link tests are skipped, with the reason, when the process can't create links.
