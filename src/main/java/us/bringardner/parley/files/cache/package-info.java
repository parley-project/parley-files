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
/**
 * A caching file system: a memory head in front of a slower file system.
 * <p>
 * {@link us.bringardner.parley.files.cache.CachingFileSourceFactory} takes a folder of any file system (the backing
 * folder, which becomes its top, /) and keeps in memory the content of the files read or written (up to a count and a
 * size for each file) and the names in the folders listed. Everything above it sees only a
 * {@link us.bringardner.parley.files.FileSource}. It depends on parley-files and parley-core only, and nothing in it
 * knows a protocol or an application.
 * </p>
 * <h2>Settings</h2>
 * <table>
 * <caption>Settings, read by {@link us.bringardner.parley.files.cache.CachingFileSourceFactory#of}</caption>
 * <tr><th>Setting</th><th>Default</th><th>Meaning</th></tr>
 * <tr><td>writeMode</td><td>behind</td><td>through: a change reaches the backing file system before the call returns.
 * behind: a written file waits in memory and is sent later.</td></tr>
 * <tr><td>flushInterval</td><td>1000</td><td>Milliseconds between sends of what waits (write-behind).</td></tr>
 * <tr><td>maxDirtyBytes</td><td>64 MiB</td><td>Bytes that may wait to be sent; a writer waits when they would pass it.</td></tr>
 * <tr><td>maxCachedFiles</td><td>1,000</td><td>Clean files (and folder listings) kept; the least recently used goes first.</td></tr>
 * <tr><td>maxFileBytes</td><td>4 MiB</td><td>The largest file kept; a larger file is read and written in the backing file system.</td></tr>
 * <tr><td>flushRetryLimit</td><td>10</td><td>Sends that fail in a row and are tried again (after a delay of flushInterval, doubling to 60 s) before the cache stops for good: every later write, sync and close throws the last error, and what waited stays in memory.</td></tr>
 * <tr><td>revalidate</td><td>false</td><td>Check a kept file against the backing file system's length and last-modified time, and read it again if it changed.</td></tr>
 * <tr><td>revalidateInterval</td><td>5000</td><td>Milliseconds a kept file is trusted without a check, when revalidate is on.</td></tr>
 * <tr><td>label</td><td>none</td><td>Added to the title.</td></tr>
 * </table>
 * <h2>What to know</h2>
 * <ul>
 * <li><b>One writer.</b> The cache assumes nobody else changes the backing folder while it is open, and that a file is
 * reached by one path. A change made behind its back, and a symbolic link, hard link or linked folder that leads to
 * a file by a second path, are not noticed. With revalidate on, a change to the length or last-modified time of a kept
 * file is noticed within revalidateInterval (folder listings are not checked).</li>
 * <li><b>Order.</b> Changes reach the backing file system in the order they were made. A file that waits is sent as a
 * whole, and a file written again before it is sent is sent once. A create, delete, rename, make-a-folder, a
 * random-access stream opened for writing and a link first send everything that waits.</li>
 * <li><b>Durability.</b> In write-behind mode what waits is lost if the process stops without
 * {@link us.bringardner.parley.files.cache.CachingFileSourceFactory#disConnect()}. A caller that needs a change to
 * be safe at a moment calls {@code sync()} on the output stream or on the factory, or uses write-through.</li>
 * <li><b>Memory.</b> At most maxCachedFiles times maxFileBytes for clean files, plus maxDirtyBytes for files that wait.</li>
 * <li><b>Close it.</b> Write-behind starts a daemon thread on the first write. {@code disConnect()} sends everything
 * that waits and ends it.</li>
 * </ul>
 *
 * @since 2.0.1
 */
package us.bringardner.parley.files.cache;
