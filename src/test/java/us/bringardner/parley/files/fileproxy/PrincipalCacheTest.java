/**
 * <PRE>
 *
 * Copyright Tony Bringardner 1998, 2026 <A href="http://bringardner.com/tony">Tony Bringardner</A>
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
 */

package us.bringardner.parley.files.fileproxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** PrincipalCache: a name is looked up once for an id and then reused. */
class PrincipalCacheTest {

	@TempDir
	Path dir;

	private Path file;

	@BeforeEach
	void setUp() throws IOException {
		PrincipalCache.clear();
		file = Files.createFile(dir.resolve("a.txt"));
		// only where the "unix" attribute view exists (Linux, macOS)
		boolean unix = true;
		try {
			unix = Files.getAttribute(file, "unix:uid") instanceof Integer;
		} catch (UnsupportedOperationException | IllegalArgumentException e) {
			unix = false;
		}
		assumeTrue(unix, "no unix attribute view here");
	}

	@AfterEach
	void tearDown() {
		PrincipalCache.clear();
	}

	@Test
	void theOwnerIsLookedUpOnceForAnId() throws IOException {
		UserPrincipal first = PrincipalCache.owner(file);
		assertNotNull(first);
		assertSame(first, PrincipalCache.owner(file), "the second call reuses the name found by the first");
		assertEquals(Files.getOwner(file).getName(), first.getName());
	}

	@Test
	void theGroupIsLookedUpOnceForAnId() throws IOException {
		GroupPrincipal first = PrincipalCache.group(file);
		assertNotNull(first);
		assertSame(first, PrincipalCache.group(file));
	}

	@Test
	void clearMakesTheNextCallLookItUpAgain() throws IOException {
		UserPrincipal first = PrincipalCache.owner(file);
		PrincipalCache.clear();
		UserPrincipal second = PrincipalCache.owner(file);
		assertNotSame(first, second, "after clear the name was looked up again");
		assertEquals(first.getName(), second.getName());
	}
}
