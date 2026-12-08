package us.bringardner.parley.files.browse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.function.Function;
import java.util.regex.Pattern;

import us.bringardner.parley.files.ConnectionSettings;
import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;
import us.bringardner.parley.files.credentials.CredentialException;
import us.bringardner.parley.files.credentials.CredentialProvider;
import us.bringardner.parley.files.credentials.CredentialRef;
import us.bringardner.parley.files.credentials.Credentials;

/**
 * The connections a person has saved by name, so a program can connect them again: one
 * properties file per connection ({@code NAME.properties}) in one folder, in the format of
 * fsh's {@code connect -f FILE}. fsh's {@code connect -save} and {@code connect NAME} and the
 * files viewer's Go &gt; Favorites share the folder.
 * <p>
 * The file system's id and the path it was connected at are kept under the reserved keys
 * {@link #FACTORY_KEY} and {@link #PATH_KEY}; every other key is a connect setting of the file
 * system. Every reserved key starts with {@link #RESERVED_PREFIX}, which no file system uses
 * for a setting.
 * <p>
 * The folder is {@code ~/.parley/fsh/connections}. The Java property {@link #FOLDER_PROPERTY}
 * or the variable {@link #FOLDER_VARIABLE} moves it (see {@link #folderPath(Function)}).
 * <p>
 * A secret is never saved as a value: {@link #save} writes it as a reference, either
 * {@code @keychain:...} (the secret is stored in the keychain) or {@code @prompt:} (it is asked
 * for when the connection is made). A secret that already is a reference is saved as it is.
 * <p>
 * The folder is a {@link FileSource}, so it can be on any file system.
 */
public final class SavedConnections {

	/** The Java property that moves the folder of saved connections. */
	public static final String FOLDER_PROPERTY = "parley.fsh.connections.path";
	/** The environment variable (or a shell's variable) that moves the folder of saved connections. */
	public static final String FOLDER_VARIABLE = "FSH_CONNECTIONS";
	/** Reserved key: the id of the file system. */
	public static final String FACTORY_KEY = "fsh.factory";
	/** Reserved key: the path the file system was connected at. */
	public static final String PATH_KEY = "fsh.path";
	/**
	 * Reserved key: the folder inside the file system a program that browses it (the files viewer)
	 * shows. {@link #PATH_KEY} is where fsh mounts the file system in its tree, which is not a
	 * folder of the file system; a connection saved by fsh has no folder (the viewer opens it in the folder the file system starts in).
	 */
	public static final String FOLDER_KEY = "fsh.folder";
	/** Reserved key: the name a connection saved to a file of the caller's choosing was given. */
	public static final String NAME_KEY = "fsh.name";
	/** Every reserved key starts with this; none is a setting of a file system. */
	public static final String RESERVED_PREFIX = "fsh.";

	/** The end of a saved connection's file name. */
	public static final String SUFFIX = ".properties";

	private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");

	private final FileSource folder;

	/** @param folder the folder the connections are in; it is made when the first one is saved */
	public SavedConnections(FileSource folder) {
		if( folder == null ) {
			throw new IllegalArgumentException("A folder is required");
		}
		this.folder = folder;
	}

	/** @return the folder the connections are in */
	public FileSource getFolder() {
		return folder;
	}

	/**
	 * Where the folder is, as a path (not checked to exist): the Java property
	 * {@link #FOLDER_PROPERTY}, then the variable {@link #FOLDER_VARIABLE}, then
	 * {@code HOME/.parley/fsh/connections}.
	 *
	 * @param variables looks up a variable (a shell's, then the environment), returning null if there is none; null means the environment
	 */
	public static String folderPath(Function<String, String> variables) {
		Function<String, String> vars = variables == null ? System::getenv : variables;
		String ret = System.getProperty(FOLDER_PROPERTY);
		if( ret == null || ret.isBlank()) {
			ret = vars.apply(FOLDER_VARIABLE);
		}
		if( ret == null || ret.isBlank()) {
			String home = vars.apply("HOME");
			ret = (home == null || home.isBlank() ? System.getProperty("user.home") : home)+"/.parley/fsh/connections";
		}
		return ret.trim();
	}

	/** What a saved connection holds: how to connect it again. */
	public static final class Saved {
		/** The saved name (the file's name without .properties, or the name kept in a file saved to another place). */
		public final String name;
		/** The id of the file system. */
		public final String factory;
		/** The path fsh mounts it at; may be null in a file written by hand. */
		public final String path;
		/** The folder inside the file system a browser shows; null if none was saved (show the root). */
		public final String folder;
		/** The settings, without the reserved keys. */
		public final Properties settings;

		public Saved(String name, String factory, String path, Properties settings) {
			this(name, factory, path, null, settings);
		}

		public Saved(String name, String factory, String path, String folder, Properties settings) {
			this.name = name;
			this.factory = factory;
			this.path = path;
			this.folder = folder;
			this.settings = settings;
		}
	}

	/** Why name can't be the name of a saved connection, or null if it can. */
	public static String checkName(String name) {
		if( name == null || !VALID_NAME.matcher(name).matches()) {
			return "'"+name+"' isn't a name a connection can be saved under: use letters, digits, '_', '-' and '.', and don't start with '-' or '.'";
		}
		for(String id : FileSourceFactory.getRegisterdFactories()) {
			if( id.equalsIgnoreCase(name)) {
				return "'"+name+"' is the id of a file system, so it couldn't be told from the saved connection; use another name";
			}
		}
		return null;
	}

	private FileSource fileOf(String name) throws IOException {
		return folder.getChild(name+SUFFIX);
	}

	/** The saved connection called name, or null if there isn't one. */
	public Saved find(String name) throws IOException {
		if( name == null || !VALID_NAME.matcher(name).matches()) {
			return null;
		}
		FileSource f = fileOf(name);
		if( !f.exists() || !f.isFile()) {
			return null;
		}
		return read(f, name);
	}

	/**
	 * Reads a file saved by {@link #save} (or written by hand).
	 *
	 * @param name the name to give it unless the file keeps one
	 * @throws IOException if the file can't be read or doesn't say which file system it is for
	 */
	public static Saved read(FileSource file, String name) throws IOException {
		Properties all = new Properties();
		try (InputStream in = file.getInputStream()) {
			all.load(in);
		}
		String factory = all.getProperty(FACTORY_KEY);
		if( factory == null || factory.isBlank()) {
			throw new IOException(file+" doesn't say which file system it is for (no "+FACTORY_KEY+" setting)");
		}
		String path = all.getProperty(PATH_KEY);
		String folder = all.getProperty(FOLDER_KEY);
		String saved = all.getProperty(NAME_KEY);
		return new Saved(saved == null || saved.isBlank() ? name : saved.trim(), factory.trim(),
				path == null || path.isBlank() ? null : path.trim(),
				folder == null || folder.isBlank() ? null : folder.trim(), settingsOf(all));
	}

	/** The settings in props: everything except the reserved keys. */
	public static Properties settingsOf(Properties props) {
		Properties ret = new Properties();
		for(String key : props.stringPropertyNames()) {
			if( !key.startsWith(RESERVED_PREFIX)) {
				ret.setProperty(key, props.getProperty(key));
			}
		}
		return ret;
	}

	/** True if name is a saved connection in the folder. */
	public boolean exists(String name) throws IOException {
		return name != null && VALID_NAME.matcher(name).matches() && fileOf(name).isFile();
	}

	/** The names of the saved connections in the folder, in alphabetical order (case ignored). */
	public List<String> names() throws IOException {
		List<String> ret = new ArrayList<>();
		if( !folder.isDirectory()) {
			return ret;
		}
		FileSource[] kids = folder.listFiles();
		if( kids != null ) {
			for(FileSource k : kids) {
				String n = k.getName();
				if( n.endsWith(SUFFIX) && n.length() > SUFFIX.length() && k.isFile()) {
					ret.add(n.substring(0, n.length()-SUFFIX.length()));
				}
			}
		}
		ret.sort(String.CASE_INSENSITIVE_ORDER);
		return ret;
	}

	/**
	 * Every saved connection that can be read, in alphabetical order. One that can't be read (a
	 * file that isn't a connection) is left out; {@link #read} says why.
	 */
	public List<Saved> list() throws IOException {
		List<Saved> ret = new ArrayList<>();
		for(String n : names()) {
			try {
				ret.add(read(fileOf(n), n));
			} catch (IOException e) {
				// not a connection: left out
			}
		}
		return ret;
	}

	/** @return true if the connection was removed, false if there is none called name or it couldn't be deleted */
	public boolean remove(String name) throws IOException {
		return exists(name) && fileOf(name).delete();
	}

	/** How to save a secret that was given as a value. */
	public enum SecretChoice {
		/** Keep it in the keychain and save a reference to it. */
		REF,
		/** Save @prompt: so it is asked for each time. */
		PROMPT
	}

	/** An action that may throw, run by {@link Asker#around}. */
	@FunctionalInterface
	public interface Action<T> {
		T run() throws IOException;
	}

	/** Who {@link #save} asks, and how. */
	public interface Asker {

		/** @return true if a person can be asked; if not, a save that needs an answer is refused */
		boolean canAsk();

		/**
		 * Asks whether a secret given as a value is to be kept in the keychain or asked for each time.
		 *
		 * @param setting the name of the setting
		 * @return the answer, or null if the person gave none (the save is then given up)
		 */
		SecretChoice askSecret(String setting) throws IOException;

		/**
		 * Asks a yes/no question (is a name or a keychain entry to be replaced?).
		 *
		 * @return true for yes; false for no or no answer
		 */
		boolean confirm(String question) throws IOException;

		/**
		 * Runs an action that may need to ask for the keychain's own secret (to unlock it), so a
		 * program can set up how it asks. By default just runs it.
		 */
		default <T> T around(Action<T> action) throws IOException {
			return action.run();
		}
	}

	/** Thrown when a save is given up or refused; nothing was saved, and the message says why. */
	public static final class SaveRefused extends IOException {
		private static final long serialVersionUID = 1L;

		public SaveRefused(String message) {
			super(message);
		}
	}

	/**
	 * Saves a connection that is mounted: a file called {@code name.properties} in the folder, or
	 * target if one is given.
	 * <p>
	 * A secret setting that holds a value is, by the answer to {@link Asker#askSecret}, stored in the
	 * keychain (the file gets its {@code @keychain:} reference) or replaced by {@code @prompt:}. The
	 * questions are all asked before anything is stored or written, so a refusal saves nothing.
	 * Replacing a name that exists, or a keychain entry that holds a different secret, is asked
	 * with {@link Asker#confirm}.
	 *
	 * @param name        the name to save it under; see {@link #checkName}
	 * @param mounted     a file on the file system, whose factory has the settings (the top of the connection)
	 * @param path        where it is connected, kept to connect it there again
	 * @param target      where to write it instead of the folder, or null (the name is then kept in it, as the folder can't find it by name)
	 * @param comment     the first line of the file
	 * @param asker       who to ask
	 * @throws SaveRefused if it was given up or refused (nothing is saved)
	 * @throws IOException if it can't be written
	 */
	public void save(String name, FileSource mounted, String path, FileSource target, String comment, Asker asker) throws IOException {
		save(name, mounted, path, null, target, comment, asker);
	}

	/**
	 * As {@link #save(String, FileSource, String, FileSource, String, Asker)}, also keeping the
	 * folder inside the file system that a browser shows ({@link #FOLDER_KEY}).
	 *
	 * @param folder the folder inside the file system, or null
	 */
	public void save(String name, FileSource mounted, String path, String folder, FileSource target, String comment, Asker asker) throws IOException {
		FileSourceFactory factory = mounted.getFileSourceFactory();
		if( factory == null ) {
			throw new SaveRefused("the file system at "+path+" can't be saved: it has no factory");
		}
		// (a file system may need no settings, such as the computer's own)
		Properties props = factory.getConnectProperties();
		if( props == null ) {
			props = new Properties();
		}

		// what is written, with a secret held as a value turned into a reference
		Properties out = new Properties();
		List<String> literals = new ArrayList<>();
		for(String k : props.stringPropertyNames()) {
			String v = props.getProperty(k);
			if( v == null ) {
				continue;
			}
			if( !v.isEmpty() && factory.isSecretProperty(k) && !CredentialRef.isReference(v)) {
				literals.add(k);
			}
			out.setProperty(k, v);
		}
		literals.sort(String.CASE_INSENSITIVE_ORDER);
		FileSource file = target != null ? target : fileOf(name);

		if( !literals.isEmpty() && !asker.canAsk()) {
			// (nobody to ask: a script, or a pipe)
			throw new SaveRefused(String.join(", ", literals)+" holds a secret as a value, and there is no one to ask whether to keep it"
					+" in the keychain or ask for it each time; nothing was saved. Save it from a program that can ask, or connect with a reference such as password=@keychain:parley/NAME");
		}
		if( file.exists()) {
			String what = target != null ? target.toString() : "a saved connection called '"+name+"'";
			if( !asker.canAsk()) {
				throw new SaveRefused(what+" already exists; nothing was saved");
			}
			if( !asker.confirm("replace "+(target != null ? target.toString() : name)+"?")) {
				throw new SaveRefused("nothing was saved");
			}
		}

		// the secrets, one question each; nothing is stored until every question is answered
		List<String[]> toStore = new ArrayList<>();
		String host = props.getProperty("host");
		String user = props.getProperty("user");
		boolean first = true;
		for(String k : literals) {
			SecretChoice answer = asker.askSecret(k);
			if( answer == null ) {
				throw new SaveRefused("nothing was saved");
			}
			if( answer == SecretChoice.PROMPT ) {
				out.setProperty(k, new CredentialRef("prompt", "").toString());
			} else {
				String why = keychainProblem();
				if( why != null ) {
					throw new SaveRefused(why+"; nothing was saved");
				}
				CredentialRef base = ConnectionSettings.suggestedKeychainRef(factory.getTypeId(), user, host);
				// (a second secret of the same connection needs its own entry)
				CredentialRef ref = first && k.equalsIgnoreCase("password") ? base
						: new CredentialRef(base.scheme(), base.locator()+"/"+k);
				if( keychainHolds(asker, ref, props.getProperty(k))
						&& !asker.confirm("the keychain already holds a different secret as "+ref+"; replace it?")) {
					throw new SaveRefused("nothing was saved");
				}
				toStore.add(new String[] {k, ref.toString(), props.getProperty(k)});
				out.setProperty(k, ref.toString());
			}
			first = false;
		}
		for(String[] s : toStore) {
			char[] secret = s[2].toCharArray();
			try {
				CredentialRef ref = CredentialRef.parse(s[1]).get();
				asker.around(() -> {
					Credentials.store(ref, secret);
					return null;
				});
			} catch (CredentialException e) {
				throw new SaveRefused("couldn't store "+s[0]+" in the keychain: "+e.getMessage()+"; nothing was saved");
			} finally {
				Arrays.fill(secret, '\0');
			}
		}

		write(file, name, target != null, factory.getTypeId(), out, path, folder, comment);
	}

	/**
	 * Writes a connection whose settings are already safe to save, without asking anything: for
	 * a program that moves connections it already holds (the files viewer's old favorites). A
	 * secret setting must be empty or a reference such as {@code @prompt:}, never a value.
	 *
	 * @param name     the name to save it under; see {@link #checkName}
	 * @param factory  the id of the file system
	 * @param settings the connect settings, without the reserved keys
	 * @param path     where fsh mounts it
	 * @param folder   the folder inside the file system a browser shows, or null
	 * @param comment  the first line of the file
	 * @throws IOException if the name isn't valid, a secret is held as a value, or it can't be written
	 */
	public void write(String name, String factory, Properties settings, String path, String folder, String comment) throws IOException {
		String problem = checkName(name);
		if( problem != null ) {
			throw new IOException(problem);
		}
		FileSourceFactory f = FileSourceFactory.getFileSourceFactory(factory);
		for(String k : settings.stringPropertyNames()) {
			String v = settings.getProperty(k);
			boolean secret = f != null ? f.isSecretProperty(k) : FileSourceFactory.looksLikeSecret(k);
			if( secret && !v.isEmpty() && !CredentialRef.isReference(v)) {
				throw new IOException(k+" holds a secret as a value, which is never saved");
			}
		}
		write(fileOf(name), name, false, factory, settings, path, folder, comment);
	}

	private static void write(FileSource file, String name, boolean keepName, String factory, Properties settings, String path, String folder, String comment) throws IOException {
		Properties out = new Properties();
		out.putAll(settings);
		out.setProperty(FACTORY_KEY, factory);
		out.setProperty(PATH_KEY, path);
		if( folder != null ) {
			out.setProperty(FOLDER_KEY, folder);
		}
		if( keepName ) {
			// (a file isn't found by its name, so the name is kept in it)
			out.setProperty(NAME_KEY, name);
		}
		FileSource dir = file.getParentFile();
		if( dir != null && !dir.exists() && !dir.mkdirs()) {
			throw new SaveRefused("can't make the folder "+dir);
		}
		try (OutputStream o = file.getOutputStream()) {
			out.store(o, comment);
		}
	}

	/** Why a secret can't be kept in the keychain here, or null if it can. */
	public static String keychainProblem() {
		CredentialProvider p = Credentials.get("keychain").orElse(null);
		if( p == null ) {
			return "there is no keychain to keep the secret in";
		}
		if( !p.isAvailable()) {
			return "the keychain isn't available here: "+p.unavailableReason();
		}
		if( !p.canStore()) {
			return "the keychain can't store secrets";
		}
		return null;
	}

	/** @return true if the keychain already holds a secret as ref that is not secret (an entry that can't be read counts as none) */
	private static boolean keychainHolds(Asker asker, CredentialRef ref, String secret) {
		char[] held = null;
		try {
			held = asker.around(() -> Credentials.resolve(ref, null));
			return held != null && !new String(held).equals(secret);
		} catch (Exception e) {
			return false;
		} finally {
			if( held != null ) {
				Arrays.fill(held, '\0');
			}
		}
	}
}
