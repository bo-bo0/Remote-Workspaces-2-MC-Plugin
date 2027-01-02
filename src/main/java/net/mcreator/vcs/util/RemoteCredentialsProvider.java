/*
 * MCreator VCS plugin
 * Copyright (C) 2027, bo bo
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package net.mcreator.vcs.util;

import net.mcreator.ui.component.util.ThreadUtil;
import org.eclipse.jgit.errors.UnsupportedCredentialItem;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

import java.net.URISyntaxException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public class RemoteCredentialsProvider extends CredentialsProvider {

	private final URIish remote;
	private final String username;
	private final Supplier<String> password;
	private final CredentialsProvider interactive;

	public RemoteCredentialsProvider(String remote, String username, Supplier<String> password,
			CredentialsProvider interactive) {
		URIish parsed = null;
		try {
			if (remote != null && !remote.isBlank())
				parsed = new URIish(remote);
		} catch (URISyntaxException ignored) {
		}
		this.remote = parsed;
		this.username = username;
		this.password = password;
		this.interactive = interactive;
	}

	@Override public boolean isInteractive() {
		return true;
	}

	@Override public boolean supports(CredentialItem... items) {
		return interactive.supports(items);
	}

	@Override public boolean get(URIish uri, CredentialItem... items) throws UnsupportedCredentialItem {
		for (CredentialItem item : items)
			item.clear();
		if (uri == null)
			return false;
		if (matchesRemote(uri)) {
			var credentials = new UsernamePasswordCredentialsProvider(username, "");
			try {
				if (credentials.supports(items)) {
					AtomicReference<String> secret = new AtomicReference<>();
					ThreadUtil.runOnSwingThreadAndWait(() -> secret.set(password.get()));
					credentials.clear();
					credentials = new UsernamePasswordCredentialsProvider(username, secret.get());
					return credentials.get(uri, items);
				}
			} finally {
				credentials.clear();
			}
		}
		// private-key passphrase requests are identified by the local key URI in JGit
		if (isHttp(uri) || "ssh".equalsIgnoreCase(uri.getScheme())
				|| "file".equalsIgnoreCase(uri.getScheme()) || uri.getScheme() == null)
			return interactive.get(uri, items);
		return false;
	}

	@Override public void reset(URIish uri) {
		interactive.reset(uri);
	}

	private boolean matchesRemote(URIish uri) {
		return remote != null && isHttp(remote) && isHttp(uri)
				&& remote.getScheme().equalsIgnoreCase(uri.getScheme()) && remote.getHost() != null
				&& remote.getHost().equalsIgnoreCase(uri.getHost()) && port(remote) == port(uri)
				&& Objects.equals(remote.getRawPath(), uri.getRawPath())
				&& (Objects.equals(remote.getUser(), uri.getUser())
				|| remote.getUser() == null && Objects.equals(username, uri.getUser()));
	}

	private static boolean isHttp(URIish uri) {
		return "https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme());
	}

	private static int port(URIish uri) {
		return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}
}
