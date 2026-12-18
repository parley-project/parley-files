package us.bringardner.parley.files.credentials;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

import us.bringardner.parley.files.FileSource;
import us.bringardner.parley.files.FileSourceFactory;

/**
 * {@code @file:PATH}: the contents of a file (one trailing line end dropped). The file must be
 * readable by its owner only, as ssh requires of a private key. For servers and for the
 * secret files Docker and Kubernetes mount. {@code ~} at the start is the home directory.
 * <p>
 * The file may also be named by a {@code filesource:} URL, so it can be in any file system, such as
 * a server's data store. A URL that names a file on the local disk is held to the same owner-only
 * rule as a path. A file in another file system has no such permissions to check: it is read as it
 * is and is only as private as that file system.
 */
public class FileCredentialProvider implements CredentialProvider {

	@Override
	public String scheme() {
		return "file";
	}

	@Override
	public String description() {
		return "files readable by their owner only";
	}

	@Override
	public boolean isAvailable() {
		return true;
	}

	@Override
	public char[] resolve(CredentialRef ref, CredentialRequest request) throws CredentialException {
		FileSource remote = remote(ref);
		if( remote != null ) {
			return read(ref, remote);
		}
		Path p = path(ref);
		if( !Files.exists(p)) {
			throw new CredentialException(ref, p+" doesn't exist");
		}
		SecretFiles.checkOwnerOnly(ref, p);
		byte[] bytes = null;
		try {
			bytes = Files.readAllBytes(p);
			return SecretFiles.chomp(SecretFiles.decode(bytes, bytes.length));
		} catch (NoSuchFileException e) {
			throw new CredentialException(ref, p+" doesn't exist");
		} catch (IOException e) {
			throw new CredentialException(ref, "can't read "+p, e);
		} finally {
			if( bytes != null ) {
				Arrays.fill(bytes, (byte) 0);
			}
		}
	}

	@Override
	public boolean canStore() {
		return true;
	}

	@Override
	public void store(CredentialRef ref, char[] secret) throws CredentialException {
		FileSource remote = remote(ref);
		if( remote != null ) {
			write(ref, remote, secret);
			return;
		}
		Path p = path(ref);
		byte[] bytes = SecretFiles.encode(secret);
		try {
			SecretFiles.writeOwnerOnly(p, bytes);
		} catch (IOException e) {
			throw new CredentialException(ref, "can't write "+p, e);
		} finally {
			Arrays.fill(bytes, (byte) 0);
		}
	}

	@Override
	public void remove(CredentialRef ref) throws CredentialException {
		FileSource remote = remote(ref);
		if( remote != null ) {
			try {
				if( !remote.delete() ) {
					throw new CredentialException(ref, FileSourceFactory.safe(ref.locator())+" doesn't exist");
				}
				return;
			} catch (CredentialException e) {
				throw e;
			} catch (IOException e) {
				throw new CredentialException(ref, "can't delete "+FileSourceFactory.safe(ref.locator()), e);
			}
		}
		Path p = path(ref);
		try {
			if( !Files.deleteIfExists(p)) {
				throw new CredentialException(ref, p+" doesn't exist");
			}
		} catch (CredentialException e) {
			throw e;
		} catch (IOException e) {
			throw new CredentialException(ref, "can't delete "+p, e);
		}
	}

	private static Path path(CredentialRef ref) throws CredentialException {
		if( ref.locator().isEmpty()) {
			throw new CredentialException(ref, "names no file");
		}
		String locator = ref.locator();
		if( FileSourceFactory.isUrl(locator)) {
			// a URL for a file on the local disk: held to the same rules as a path
			return file(ref, locator).toPath();
		}
		return SecretFiles.expand(locator);
	}

	private static FileSource file(CredentialRef ref, String locator) throws CredentialException {
		try {
			return FileSource.of(locator);
		} catch (IOException | RuntimeException e) {
			throw new CredentialException(ref, "can't open "+FileSourceFactory.safe(locator), e);
		}
	}

	/**
	 * The file a {@code filesource:} URL names when it is not on the local disk, or null when the
	 * reference is a path or names a local file (the path rules apply to those).
	 */
	private static FileSource remote(CredentialRef ref) throws CredentialException {
		String locator = ref.locator();
		if( locator.isEmpty() || !FileSourceFactory.isUrl(locator)) {
			return null;
		}
		FileSource file = file(ref, locator);
		try {
			file.toFile();
			return null;
		} catch (UnsupportedOperationException e) {
			return file;
		}
	}

	private static char[] read(CredentialRef ref, FileSource file) throws CredentialException {
		String name = FileSourceFactory.safe(ref.locator());
		byte[] bytes = null;
		try {
			if( !file.exists()) {
				throw new CredentialException(ref, name+" doesn't exist");
			}
			try (InputStream in = file.getInputStream()) {
				bytes = in.readAllBytes();
			}
			return SecretFiles.chomp(SecretFiles.decode(bytes, bytes.length));
		} catch (CredentialException e) {
			throw e;
		} catch (IOException e) {
			throw new CredentialException(ref, "can't read "+name, e);
		} finally {
			if( bytes != null ) {
				Arrays.fill(bytes, (byte) 0);
			}
		}
	}

	private static void write(CredentialRef ref, FileSource file, char[] secret) throws CredentialException {
		String name = FileSourceFactory.safe(ref.locator());
		byte[] bytes = SecretFiles.encode(secret);
		try {
			FileSource dir = file.getParentFile();
			if( dir != null && !dir.exists()) {
				dir.mkdirs();
			}
			try (OutputStream out = file.getOutputStream()) {
				out.write(bytes);
			}
		} catch (IOException e) {
			throw new CredentialException(ref, "can't write "+name, e);
		} finally {
			Arrays.fill(bytes, (byte) 0);
		}
	}
}
