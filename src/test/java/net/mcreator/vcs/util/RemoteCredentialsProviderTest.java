package net.mcreator.vcs.util;

import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RemoteCredentialsProviderTest {

	private static final String REMOTE = "https://example.invalid/owner/repo.git";
	private final AtomicInteger passwordReads = new AtomicInteger();
	private final Prompt prompt = new Prompt();

	private RemoteCredentialsProvider provider(String remote) {
		return new RemoteCredentialsProvider(remote, "account", () -> {
			assertTrue(SwingUtilities.isEventDispatchThread());
			passwordReads.incrementAndGet();
			return "workspace-token";
		}, prompt);
	}

	@ParameterizedTest
	@ValueSource(strings = { REMOTE, "https://EXAMPLE.invalid/owner/repo.git",
			"https://example.invalid:443/owner/repo.git", "https://account@example.invalid/owner/repo.git" })
	void savedCredentialsAreLimitedToTheSameRepositoryAndAccount(String target) throws Exception {
		var username = new CredentialItem.Username();
		var password = new CredentialItem.Password();
		assertTrue(provider(REMOTE).get(new URIish(target), username, password));
		assertEquals("account", username.getValue());
		assertArrayEquals("workspace-token".toCharArray(), password.getValue());
		assertEquals(1, passwordReads.get());
		assertEquals(0, prompt.calls);
	}

	@ParameterizedTest
	@ValueSource(strings = { "https://other.invalid/owner/repo.git", "https://example.invalid:8443/owner/repo.git",
			"https://example.invalid:0/owner/repo.git", "https://example.invalid/owner/r%65po.git",
			"http://example.invalid/owner/repo.git", "https://other@example.invalid/owner/repo.git",
			"https://example.invalid/other/repo.git", "https://example.invalid/owner/repo.git/extra",
			"https://example.invalid/owner/repo.git-other", "https://example.invalid/owner/Repo.git",
			"ssh://git@example.invalid/owner/repo.git", "git@example.invalid:owner/repo.git",
			"file:///keys/test-key", "./test-key" })
	void unrelatedTargetsUseTheirOwnCredentialsWithoutReadingTheSavedToken(String target) throws Exception {
		var username = new CredentialItem.Username();
		var password = new CredentialItem.Password();
		username.setValue("stale-account");
		password.setValue("stale-token".toCharArray());
		URIish uri = new URIish(target);
		assertTrue(provider(REMOTE).get(uri, username, password));
		assertEquals(uri, prompt.uri);
		assertEquals("other-account", username.getValue());
		assertArrayEquals("other-token".toCharArray(), password.getValue());
		assertEquals(0, passwordReads.get());
		assertEquals(1, prompt.calls);
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = { "https://[", "git@example.invalid:owner/repo.git", "file:///repo.git" })
	void missingOrNonHttpSavedRemoteCannotAuthorizeAnHttpTarget(String remote) throws Exception {
		assertTrue(provider(remote).get(new URIish(REMOTE), new CredentialItem.Password()));
		assertEquals(0, passwordReads.get());
		assertEquals(1, prompt.calls);
	}

	@Test void explicitRemoteAccountCannotBeChanged() throws Exception {
		var provider = provider("https://account@example.invalid/owner/repo.git");
		assertTrue(provider.get(new URIish("https://other@example.invalid/owner/repo.git"),
				new CredentialItem.Password()));
		assertEquals(0, passwordReads.get());
		assertEquals(1, prompt.calls);
	}

	@Test void unsupportedTargetsAreRejectedAndClearExistingItems() throws Exception {
		var password = new CredentialItem.Password();
		for (URIish uri : new URIish[] { null, new URIish("git://example.invalid/repo.git") }) {
			password.setValue("stale-token".toCharArray());
			assertFalse(provider(REMOTE).get(uri, password));
			assertNull(password.getValue());
		}
		assertEquals(0, passwordReads.get());
		assertEquals(0, prompt.calls);
	}

	@Test void cancelledOtherTargetDoesNotRetainSavedCredentials() throws Exception {
		var provider = provider(REMOTE);
		var username = new CredentialItem.Username();
		var password = new CredentialItem.Password();
		assertTrue(provider.get(new URIish(REMOTE), username, password));
		prompt.accept = false;
		assertFalse(provider.get(new URIish("https://other.invalid/repo.git"), username, password));
		assertNull(username.getValue());
		assertNull(password.getValue());
		assertEquals(1, passwordReads.get());
	}

	@Test void trustRequestsUseExplicitPromptWithoutReadingToken() throws Exception {
		var trust = new CredentialItem.YesNoType("Trust host");
		var provider = provider(REMOTE);
		assertTrue(provider.isInteractive());
		assertTrue(provider.supports(trust));
		assertTrue(provider.get(new URIish(REMOTE), trust));
		assertFalse(trust.getValue());
		assertEquals(0, passwordReads.get());
		assertEquals(1, prompt.calls);
	}

	private static class Prompt extends CredentialsProvider {
		private int calls;
		private URIish uri;
		private boolean accept = true;

		@Override public boolean isInteractive() { return true; }
		@Override public boolean supports(CredentialItem... items) { return true; }

		@Override public boolean get(URIish uri, CredentialItem... items) {
			calls++;
			this.uri = uri;
			for (CredentialItem item : items) {
				if (item instanceof CredentialItem.Username username) {
					assertNull(username.getValue());
					if (accept)
						username.setValue("other-account");
				} else if (item instanceof CredentialItem.Password password) {
					assertNull(password.getValue());
					if (accept)
						password.setValue("other-token".toCharArray());
				}
			}
			return accept;
		}
	}
}
