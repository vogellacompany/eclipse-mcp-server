package com.vogella.eclipse.mcp.git.internal;

import org.eclipse.core.runtime.ILog;
import org.eclipse.egit.core.Activator;
import org.eclipse.egit.core.credentials.UserPasswordCredentials;
import org.eclipse.equinox.security.storage.StorageException;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.NetRCCredentialsProvider;
import org.eclipse.jgit.transport.URIish;

/** Answers with the credentials EGit has stored or the .netrc file holds, and never opens EGit's login dialog. */
final class StoredCredentials extends NetRCCredentialsProvider {

	@Override
	public boolean get(URIish uri, CredentialItem... items) {
		UserPasswordCredentials stored = stored(uri);
		if (stored == null) {
			return super.get(uri, items);
		}
		for (CredentialItem item : items) {
			switch (item) {
			case CredentialItem.Username user -> user.setValue(stored.getUser());
			case CredentialItem.Password password -> password.setValue(stored.getPassword().toCharArray());
			default -> {
				return super.get(uri, items);
			}
			}
		}
		return true;
	}

	private static UserPasswordCredentials stored(URIish uri) {
		try {
			return Activator.getDefault().getCredentialsStore().getCredentials(uri);
		} catch (StorageException e) {
			ILog.get().warn("The credentials stored for " + uri + " could not be read", e);
			return null;
		}
	}
}
