package us.bringardner.parley.files.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.browse.SavedConnections.Asker;
import us.bringardner.parley.files.browse.SavedConnections.SaveRefused;
import us.bringardner.parley.files.browse.SavedConnections.SecretChoice;
import us.bringardner.parley.files.credentials.CredentialException;
import us.bringardner.parley.files.credentials.CredentialProvider;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.credentials.CredentialRequest;
import us.bringardner.parley.files.credentials.Credentials;
import us.bringardner.parley.files.memory.MemoryFileSourceFactory;

/** The saved connections folder, on a memory file system: no file or keychain of the computer is touched. */
public class TestSavedConnections {

	/** A keychain kept in memory. */
	static final class MemoryKeychain implements CredentialProvider {
		final Map<String, String> secrets = new HashMap<>();

		@Override
		public String scheme() {
			return "keychain";
		}

		@Override
		public boolean isAvailable() {
			return true;
		}

		@Override
		public char[] resolve(CredentialRef ref, CredentialRequest request) throws CredentialException {
			String s = secrets.get(ref.locator());
			if( s == null ) {
				throw new CredentialException(ref, "not stored");
			}
			return s.toCharArray();
		}

		@Override
		public boolean canStore() {
			return true;
		}

		@Override
		public void store(CredentialRef ref, char[] secret) throws CredentialException {
			secrets.put(ref.locator(), new String(secret));
		}
	}

	/** A memory file system with a user, a host and a password among its connect settings. */
	static final class SecretMemory extends MemoryFileSourceFactory {
		private static final long serialVersionUID = 1L;
		private final Properties extra = new Properties();

		SecretMemory(String user, String host, String password) {
			if( user != null ) {
				extra.setProperty("user", user);
			}
			if( host != null ) {
				extra.setProperty("host", host);
			}
			if( password != null ) {
				extra.setProperty("password", password);
			}
		}

		@Override
		public Properties getConnectProperties() {
			Properties ret = super.getConnectProperties();
			ret.putAll(extra);
			return ret;
		}
	}

	/** An asker with scripted answers. */
	static final class Scripted implements Asker {
		boolean canAsk = true;
		SecretChoice choice = SecretChoice.REF;
		boolean yes = true;
		final List<String> questions = new ArrayList<>();

		@Override
		public boolean canAsk() {
			return canAsk;
		}

		@Override
		public SecretChoice askSecret(String setting) {
			questions.add(setting);
			return choice;
		}

		@Override
		public boolean confirm(String question) {
			questions.add(question);
			return yes;
		}
	}

	private static MemoryKeychain keychain;
	private static CredentialProvider savedKeychain;

	private MemoryFileSourceFactory fs;
	private SavedConnections saved;

	@BeforeAll
	public static void beforeAll() {
		savedKeychain = Credentials.get("keychain").orElse(null);
		keychain = new MemoryKeychain();
		Credentials.register(keychain);
	}

	@AfterAll
	public static void afterAll() {
		if( savedKeychain == null ) {
			Credentials.unregister("keychain");
		} else {
			Credentials.register(savedKeychain);
		}
	}

	@BeforeEach
	public void before() throws IOException {
		keychain.secrets.clear();
		fs = new MemoryFileSourceFactory();
		assertTrue(fs.connect(new Properties()));
		saved = new SavedConnections(fs.listRoots()[0].getChild("connections"));
	}

	@AfterEach
	public void after() throws IOException {
		fs.disConnect();
	}

	private MemoryFileSourceFactory secretMemory(String user, String host, String password) throws IOException {
		MemoryFileSourceFactory f = new SecretMemory(user, host, password);
		assertTrue(f.connect(new Properties()));
		return f;
	}

	private String text(FileSource f) throws IOException {
		try (InputStream in = f.getInputStream()) {
			return new String(in.readAllBytes());
		}
	}

	@Test
	public void saveFindListAndRemove() throws IOException {
		MemoryFileSourceFactory m = secretMemory(null, null, null);
		try {
			Scripted asker = new Scripted();
			saved.save("zeta", m.listRoots()[0], "/z", null, "test", asker);
			saved.save("Alpha", m.listRoots()[0], "/a", null, "test", asker);
			assertTrue(asker.questions.isEmpty(), "nothing to ask when there is no secret");

			assertEquals(List.of("Alpha", "zeta"), saved.names(), "alphabetical, case ignored");
			assertEquals(2, saved.list().size());
			SavedConnections.Saved s = saved.find("zeta");
			assertEquals("memory", s.factory);
			assertEquals("/z", s.path);
			assertNull(s.folder, "fsh saves where it mounts, not a folder");
			assertEquals("MemoryFileSet", s.settings.getProperty("name"));
			assertFalse(s.settings.containsKey(SavedConnections.FACTORY_KEY), "reserved keys are not settings");
			assertNull(saved.find("nobody"));

			assertTrue(saved.remove("zeta"));
			assertFalse(saved.remove("zeta"));
			assertEquals(List.of("Alpha"), saved.names());
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void namesAreChecked() {
		assertNotNull(SavedConnections.checkName("a/b"));
		assertNotNull(SavedConnections.checkName("-x"));
		assertNotNull(SavedConnections.checkName("MEMORY"), "the id of a file system, any case");
		assertNull(SavedConnections.checkName("prod-1.a_b"));
	}

	@Test
	public void aFileThatIsNotAConnectionIsLeftOutOfTheList() throws IOException {
		FileSource dir = saved.getFolder();
		assertTrue(dir.mkdirs());
		try (OutputStream o = dir.getChild("broken.properties").getOutputStream()) {
			o.write("host=x\n".getBytes());
		}
		assertEquals(List.of("broken"), saved.names());
		assertTrue(saved.list().isEmpty());
		assertThrows(IOException.class, () -> saved.find("broken"));
	}

	@Test
	public void aSecretIsSavedAsARefOrAsPrompt() throws IOException {
		MemoryFileSourceFactory m = secretMemory("tester", "h1", "hunter2");
		try {
			Scripted asker = new Scripted();
			saved.save("kc", m.listRoots()[0], "/", null, "test", asker);
			assertEquals(List.of("password"), asker.questions);
			String file = text(saved.getFolder().getChild("kc.properties"));
			assertFalse(file.contains("hunter2"));
			assertEquals("@keychain:parley/memory/tester@h1", saved.find("kc").settings.getProperty("password"));
			assertEquals("hunter2", keychain.secrets.get("parley/memory/tester@h1"));

			asker.choice = SecretChoice.PROMPT;
			saved.save("pr", m.listRoots()[0], "/", null, "test", asker);
			assertEquals("@prompt:", saved.find("pr").settings.getProperty("password"));
			assertFalse(text(saved.getFolder().getChild("pr.properties")).contains("hunter2"));
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void aReferenceIsSavedAsItIs() throws IOException {
		MemoryFileSourceFactory m = secretMemory("u", "h", "@env:NO_SUCH_VARIABLE_FOR_THIS_TEST");
		try {
			Scripted asker = new Scripted();
			asker.canAsk = false;
			saved.save("ref", m.listRoots()[0], "/", null, "test", asker);
			assertEquals("@env:NO_SUCH_VARIABLE_FOR_THIS_TEST", saved.find("ref").settings.getProperty("password"));
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void nothingIsSavedWhenNoOneCanBeAsked() throws IOException {
		MemoryFileSourceFactory m = secretMemory("u", "h", "hunter2");
		try {
			Scripted asker = new Scripted();
			asker.canAsk = false;
			SaveRefused e = assertThrows(SaveRefused.class, () -> saved.save("x", m.listRoots()[0], "/", null, "test", asker));
			assertTrue(e.getMessage().contains("password"), e.getMessage());
			assertFalse(saved.exists("x"));
			assertTrue(keychain.secrets.isEmpty());
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void givingNoAnswerSavesNothing() throws IOException {
		MemoryFileSourceFactory m = secretMemory("u", "h", "hunter2");
		try {
			Scripted asker = new Scripted();
			asker.choice = null;
			assertThrows(SaveRefused.class, () -> saved.save("x", m.listRoots()[0], "/", null, "test", asker));
			assertFalse(saved.exists("x"));
			assertTrue(keychain.secrets.isEmpty());
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void noKeychainRefusesARef() throws IOException {
		MemoryFileSourceFactory m = secretMemory("u", "h", "hunter2");
		Credentials.unregister("keychain");
		try {
			SaveRefused e = assertThrows(SaveRefused.class, () -> saved.save("x", m.listRoots()[0], "/", null, "test", new Scripted()));
			assertTrue(e.getMessage().contains("no keychain"), e.getMessage());
			assertFalse(saved.exists("x"));
		} finally {
			Credentials.register(keychain);
			m.disConnect();
		}
	}

	@Test
	public void aNameIsReplacedOnlyWhenAsked() throws IOException {
		MemoryFileSourceFactory m = secretMemory(null, null, null);
		try {
			Scripted asker = new Scripted();
			saved.save("n", m.listRoots()[0], "/one", null, "test", asker);

			asker.yes = false;
			assertThrows(SaveRefused.class, () -> saved.save("n", m.listRoots()[0], "/two", null, "test", asker));
			assertEquals("/one", saved.find("n").path);

			asker.yes = true;
			saved.save("n", m.listRoots()[0], "/two", null, "test", asker);
			assertEquals("/two", saved.find("n").path);

			asker.canAsk = false;
			assertThrows(SaveRefused.class, () -> saved.save("n", m.listRoots()[0], "/three", null, "test", asker));
			assertEquals("/two", saved.find("n").path);
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void aKeychainEntryIsReplacedOnlyWhenAsked() throws IOException {
		MemoryFileSourceFactory a = secretMemory("tester", "h1", "hunter2");
		MemoryFileSourceFactory b = secretMemory("tester", "h1", "other");
		try {
			Scripted asker = new Scripted();
			saved.save("one", a.listRoots()[0], "/", null, "test", asker);
			asker.questions.clear();
			saved.save("same", a.listRoots()[0], "/", null, "test", asker);
			assertEquals(List.of("password"), asker.questions, "the same secret asks nothing more");

			asker.yes = false;
			assertThrows(SaveRefused.class, () -> saved.save("two", b.listRoots()[0], "/", null, "test", asker));
			assertEquals("hunter2", keychain.secrets.get("parley/memory/tester@h1"));
			assertFalse(saved.exists("two"));

			asker.yes = true;
			saved.save("two", b.listRoots()[0], "/", null, "test", asker);
			assertEquals("other", keychain.secrets.get("parley/memory/tester@h1"));
		} finally {
			a.disConnect();
			b.disConnect();
		}
	}

	@Test
	public void aFileOfTheCallersChoiceKeepsTheName() throws IOException {
		MemoryFileSourceFactory m = secretMemory(null, null, null);
		try {
			FileSource file = fs.listRoots()[0].getChild("elsewhere").getChild("copy.properties");
			saved.save("copy", m.listRoots()[0], "/c", file, "test", new Scripted());
			assertTrue(file.isFile());
			assertFalse(saved.exists("copy"), "not in the folder");
			SavedConnections.Saved s = SavedConnections.read(file, "file");
			assertEquals("copy", s.name);
			assertEquals("/c", s.path);
		} finally {
			m.disConnect();
		}
	}

	@Test
	public void theFolderMoves() {
		String was = System.getProperty(SavedConnections.FOLDER_PROPERTY);
		try {
			System.clearProperty(SavedConnections.FOLDER_PROPERTY);
			assertEquals("/h/.parley/fsh/connections", SavedConnections.folderPath(v -> v.equals("HOME") ? "/h" : null));
			assertEquals("/v", SavedConnections.folderPath(v -> v.equals(SavedConnections.FOLDER_VARIABLE) ? "/v" : "/h"));
			System.setProperty(SavedConnections.FOLDER_PROPERTY, "/p");
			assertEquals("/p", SavedConnections.folderPath(v -> "/v"), "the property comes first");
		} finally {
			if( was == null ) {
				System.clearProperty(SavedConnections.FOLDER_PROPERTY);
			} else {
				System.setProperty(SavedConnections.FOLDER_PROPERTY, was);
			}
		}
	}

	@Test
	public void aRecentFileCanBeMadeFromASavedConnection() throws IOException {
		Properties p = new Properties();
		p.setProperty("host", "h,1=2");
		p.setProperty("password", "@keychain:parley/x");
		RecentFile r = RecentFile.of("sftp", p, "/a|b");
		assertEquals("sftp", r.getId());
		assertEquals("/a|b", r.getPath());
		assertEquals("h,1=2", r.getProperties().getProperty("host"));
		assertEquals("@keychain:parley/x", r.getProperties().getProperty("password"));
		assertTrue(r.getMissingSecrets().isEmpty(), "a reference needs no prompt");
	}

	@Test
	public void writeSavesWhatIsAlreadySafe() throws IOException {
		Properties p = new Properties();
		p.setProperty("host", "h");
		p.setProperty("password", "@prompt:");
		saved.write("moved", "sftp", p, "/x", "/srv/docs", "test");
		SavedConnections.Saved s = saved.find("moved");
		assertEquals("sftp", s.factory);
		assertEquals("/x", s.path);
		assertEquals("/srv/docs", s.folder);
		assertEquals("@prompt:", s.settings.getProperty("password"));
		assertFalse(s.settings.containsKey(SavedConnections.FOLDER_KEY));

		p.setProperty("password", "hunter2");
		assertThrows(IOException.class, () -> saved.write("bad", "sftp", p, "/x", null, "test"));
		assertFalse(saved.exists("bad"));
		assertThrows(IOException.class, () -> saved.write("a/b", "sftp", new Properties(), "/x", null, "test"));
	}

	@Test
	public void aFolderInsideTheFileSystemIsKeptApartFromTheMountPath() throws IOException {
		MemoryFileSourceFactory m = secretMemory(null, null, null);
		try {
			saved.save("docs", m.listRoots()[0], "/docs", "/home/me/docs", null, "test", new Scripted());
			SavedConnections.Saved s = saved.find("docs");
			assertEquals("/docs", s.path);
			assertEquals("/home/me/docs", s.folder);
			assertFalse(s.settings.containsKey(SavedConnections.FOLDER_KEY));
		} finally {
			m.disConnect();
		}
	}
}
