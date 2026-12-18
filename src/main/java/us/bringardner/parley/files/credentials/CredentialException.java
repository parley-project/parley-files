package us.bringardner.parley.files.credentials;

import java.io.IOException;

/**
 * A reference couldn't be resolved, stored or removed. The message names the reference and
 * says why; it never holds a secret, so it is safe to show and log.
 */
public class CredentialException extends IOException {

	private static final long serialVersionUID = 1L;

	private final CredentialRef ref;

	public CredentialException(CredentialRef ref, String reason) {
		super(prefix(ref)+reason);
		this.ref = ref;
	}

	public CredentialException(CredentialRef ref, String reason, Throwable cause) {
		super(prefix(ref)+reason, cause);
		this.ref = ref;
	}

	/**
	 * The reference for a message. A {@code filesource:} URL in it keeps its query out: that is where a
	 * file system's connection settings, and secrets, are.
	 */
	private static String prefix(CredentialRef ref) {
		if( ref == null ) {
			return "";
		}
		String shown = ref.toString();
		int url = shown.toLowerCase().indexOf("filesource:");
		if( url >= 0 ) {
			int query = shown.indexOf('?', url);
			if( query >= 0 ) {
				shown = shown.substring(0, query)+"?...";
			}
		}
		return shown+": ";
	}

	/** The reference that failed, or null. */
	public CredentialRef getRef() {
		return ref;
	}
}
