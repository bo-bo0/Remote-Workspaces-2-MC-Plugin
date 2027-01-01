package net.mcreator.vcs.workspace;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.util.VCSBranches;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.ReceivePack;
import org.eclipse.jgit.transport.RefAdvertiser;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UploadPack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.*;
import java.awt.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class RemoteAuthenticationTest extends SwingTestSupport {

	@TempDir Path directory;
	private Timer driver;
	private final AtomicInteger prompts = new AtomicInteger();
	private final AtomicReference<Throwable> failure = new AtomicReference<>();

	@AfterEach void stopDriver() throws Exception {
		if (driver != null)
			onSwingThread(() -> { driver.stop(); return null; });
		if (failure.get() != null)
			throw new AssertionError(failure.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void fetchAllAndPushAuthenticateSeparatelyForOtherHostsAndPorts(boolean sameHost) throws Exception {
		try (Server trusted = new Server("trusted", "account", "workspace-token");
			 Server other = new Server("other", "other-account", "other-token");
			 Git local = localRepository()) {
			String remote = trusted.url("localhost");
			String otherRemote = other.url(sameHost ? "localhost" : "127.0.0.1");
			VCSInfo info = new VCSInfo(remote, "account", "workspace-token", false);
			var credentials = info.getCredentialsProvider(directory.toFile(), null);
			local.remoteAdd().setName("origin").setUri(new URIish(remote)).call();
			local.remoteAdd().setName("other").setUri(new URIish(otherRemote)).call();
			startDriver(otherRemote, true);

			assertTrue(VCSBranches.push(local, "master", new VCSBranches.RemoteBranch("origin", "refs/heads/master"),
					credentials, null));
			assertEquals(0, prompts.get());
			assertTrue(VCSBranches.push(local, "master", new VCSBranches.RemoteBranch("other", "refs/heads/master"),
					credentials, null));
			VCSBranches.fetchAll(local, credentials, null);

			assertEquals(local.getRepository().resolve("HEAD"), other.git.getRepository().resolve("refs/heads/master"));
			assertTrue(trusted.authorizations.contains(basic("account", "workspace-token")));
			assertTrue(other.authorizations.contains(basic("other-account", "other-token")));
			assertFalse(other.authorizations.contains(basic("account", "workspace-token")));
			assertTrue(prompts.get() >= 2);
			assertEquals("workspace-token", info.getPasswordDirect());
		}
	}

	@Test void cancelledForeignAuthenticationSendsNoTokenAndPreservesLocalWork() throws Exception {
		try (Server server = new Server("other", "other-account", "other-token"); Git local = localRepository()) {
			String target = server.url("127.0.0.1");
			var info = new VCSInfo("https://example.invalid/repo.git", "account", "workspace-token", false);
			var head = local.getRepository().resolve("HEAD");
			byte[] index = Files.readAllBytes(local.getRepository().getIndexFile().toPath());
			startDriver(target, false);
			assertThrows(TransportException.class, () -> local.fetch().setRemote(target)
					.setCredentialsProvider(info.getCredentialsProvider(directory.toFile(), null)).call());
			assertTrue(server.authorizations.isEmpty());
			assertEquals(head, local.getRepository().resolve("HEAD"));
			assertArrayEquals(index, Files.readAllBytes(local.getRepository().getIndexFile().toPath()));
			assertEquals("local work", Files.readString(directory.resolve("local/work.txt")));
		}
	}

	@Test void sshConnectionUsesSeparateHttpAuthenticationForHttpTarget() throws Exception {
		try (Server server = new Server("other", "other-account", "other-token")) {
			String target = server.url("127.0.0.1");
			var info = new VCSInfo("git@example.invalid:repo.git", "account", "workspace-token", false);
			startDriver(target, true);
			assertTrue(Git.lsRemoteRepository().setRemote(target)
					.setCredentialsProvider(info.getCredentialsProvider(directory.toFile(), null)).call().isEmpty());
			assertTrue(server.authorizations.contains(basic("other-account", "other-token")));
			assertFalse(server.authorizations.contains(basic("account", "workspace-token")));
		}
	}

	private Git localRepository() throws Exception {
		Git git = Git.init().setInitialBranch("master").setDirectory(directory.resolve("local").toFile()).call();
		Files.writeString(directory.resolve("local/work.txt"), "local work");
		git.add().addFilepattern(".").call();
		git.commit().setMessage("local work").setAuthor("Test", "test@example.invalid").call();
		return git;
	}

	private void startDriver(String target, boolean accept) throws Exception {
		driver = onSwingThread(() -> {
			Timer timer = new Timer(10, event -> {
				for (Window window : Window.getWindows()) {
					if (!(window instanceof JDialog dialog) || !window.isShowing()
							|| !dialog.getTitle().equals(L10N.t("dialog.vcs.info_account_authentication")))
						continue;
					try {
						assertTrue(components(dialog, JLabel.class).stream().anyMatch(label -> target.equals(label.getText())));
						assertTrue(components(dialog, JCheckBox.class).isEmpty());
						var fields = components(dialog, JTextField.class);
						assertEquals(2, fields.size());
						for (JTextField field : fields) {
							assertEquals("", field.getText());
							field.setText(field instanceof JPasswordField ? "other-token" : "other-account");
						}
						prompts.incrementAndGet();
						components(dialog, JOptionPane.class).getFirst()
								.setValue(accept ? JOptionPane.OK_OPTION : JOptionPane.CANCEL_OPTION);
					} catch (Throwable ex) {
						failure.set(ex);
						components(dialog, JOptionPane.class).getFirst().setValue(JOptionPane.CANCEL_OPTION);
					}
				}
			});
			timer.start();
			return timer;
		});
	}

	private static <T> List<T> components(Container container, Class<T> type) {
		List<T> matches = new ArrayList<>();
		for (Component component : container.getComponents()) {
			if (type.isInstance(component))
				matches.add(type.cast(component));
			if (component instanceof Container child)
				matches.addAll(components(child, type));
		}
		return matches;
	}

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private class Server implements AutoCloseable {
		private final Git git;
		private final HttpServer server;
		private final String authorization;
		private final List<String> authorizations = new CopyOnWriteArrayList<>();

		Server(String name, String username, String password) throws Exception {
			git = Git.init().setBare(true).setInitialBranch("master").setDirectory(directory.resolve(name).toFile()).call();
			authorization = basic(username, password);
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/repo.git/", this::handle);
			server.start();
		}

		String url(String host) {
			return "http://" + host + ":" + server.getAddress().getPort() + "/repo.git";
		}

		private void handle(HttpExchange exchange) throws IOException {
			try (exchange) {
				String supplied = exchange.getRequestHeaders().getFirst("Authorization");
				if (supplied != null)
					authorizations.add(supplied);
				if (!authorization.equals(supplied)) {
					exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"Test\"");
					exchange.sendResponseHeaders(401, -1);
					return;
				}
				boolean advertise = exchange.getRequestURI().getPath().endsWith("/info/refs");
				String service = advertise ? exchange.getRequestURI().getQuery().substring("service=".length())
						: exchange.getRequestURI().getPath().substring("/repo.git/".length());
				ByteArrayOutputStream body = new ByteArrayOutputStream();
				InputStream request = "gzip".equals(exchange.getRequestHeaders().getFirst("Content-Encoding"))
						? new GZIPInputStream(exchange.getRequestBody()) : exchange.getRequestBody();
				PacketLineOut packets = new PacketLineOut(body);
				if (advertise) {
					packets.writeString("# service=" + service + "\n");
					packets.end();
				}
				if (service.equals("git-upload-pack")) {
					try (UploadPack upload = new UploadPack(git.getRepository())) {
						upload.setBiDirectionalPipe(false);
						if (advertise)
							upload.sendAdvertisedRefs(new RefAdvertiser.PacketLineOutRefAdvertiser(packets));
						else
							upload.upload(request, body, null);
					}
				} else {
					ReceivePack receive = new ReceivePack(git.getRepository());
					receive.setBiDirectionalPipe(false);
					if (advertise)
						receive.sendAdvertisedRefs(new RefAdvertiser.PacketLineOutRefAdvertiser(packets));
					else
						receive.receive(request, body, null);
				}
				exchange.getResponseHeaders().set("Content-Type", "application/x-" + service
						+ (advertise ? "-advertisement" : "-result"));
				exchange.sendResponseHeaders(200, body.size());
				body.writeTo(exchange.getResponseBody());
			} catch (Exception ex) {
				failure.set(ex);
				throw new IOException(ex);
			}
		}

		@Override public void close() {
			server.stop(0);
			git.close();
		}
	}
}
