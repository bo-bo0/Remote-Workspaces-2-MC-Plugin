package net.mcreator.vcs.util;

import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.workspace.VCSInfo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.StashApplyFailureException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class VCSPullTest extends SwingTestSupport {

	@TempDir Path directory;
	private final VCSInfo info = new VCSInfo("", "", null, true);

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void successfulPullPreservesStagedUnstagedDeletedAndUntrackedWork(boolean diverged) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			if (diverged)
				commit(client, "local.txt", "local commit");
			RevCommit previous = previousStash(client);
			localChanges(client);
			ObjectId staged = client.getRepository().readDirCache().getEntry("base.txt").getObjectId();
			fetch(client);

			assertTrue(VCSCommits.pullRemote(client, incoming, info, null, (git, conflicts, handles, dryRun) -> {
				assertTrue(dryRun);
				assertFalse(conflicts);
				assertTrue(git.status().call().isClean());
				return false;
			}));

			assertTrue(VCSCommits.isAlreadyUpToDate(client, incoming));
			assertEquals(diverged ? 2 : 1, head(client).getParentCount());
			assertEquals(incoming, head(server));
			assertEquals("incoming", Files.readString(path(client, "incoming.txt")));
			assertEquals(staged, client.getRepository().readDirCache().getEntry("base.txt").getObjectId());
			assertLocalChanges(client);
			var status = client.status().call();
			assertTrue(status.getChanged().contains("base.txt"));
			assertTrue(status.getModified().containsAll(List.of("base.txt", "added.txt")));
			assertTrue(status.getAdded().contains("added.txt"));
			assertTrue(status.getRemoved().contains("staged-delete.txt"));
			assertTrue(status.getMissing().contains("unstaged-delete.txt"));
			assertTrue(status.getUntracked().contains("untracked.txt"));
			assertFalse(status.getChanged().contains("incoming.txt"));
			assertRecoveryStash(client, previous);
			assertEquals(RepositoryState.SAFE, client.getRepository().getRepositoryState());
		}
	}

	@Test void independentEditsInTheSameFileKeepTheirStagingBoundary() throws Exception {
		try (Git server = server()) {
			commit(server, ".gitattributes", "base.txt text eol=lf\n");
			String base = "first\nsecond\nthird\nfourth\nfifth\nsixth\nseventh\n";
			commit(server, "base.txt", base);
			try (Git client = cloneRepository(server)) {
				RevCommit incoming = commit(server, "base.txt", base.replace("fourth", "incoming"));
				Files.writeString(path(client, "base.txt"), base.replace("first", "staged"));
				client.add().addFilepattern("base.txt").call();
				Files.writeString(path(client, "base.txt"), base.replace("first", "staged").replace("seventh", "unstaged"));
				fetch(client);

				assertTrue(VCSCommits.pullRemote(client, incoming, info, null,
						(git, conflicts, handles, dryRun) -> false));

				assertEquals(incoming, head(client));
				assertEquals(base.replace("first", "staged").replace("fourth", "incoming").replace("seventh", "unstaged"),
						Files.readString(path(client, "base.txt")));
				assertEquals(base.replace("first", "staged").replace("fourth", "incoming"), new String(client.getRepository().open(
						client.getRepository().readDirCache().getEntry("base.txt").getObjectId()).getBytes(), StandardCharsets.UTF_8));
			}
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void dryRunRefusalRestoresExactIndexAndWorkingFiles(boolean conflict) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, conflict ? "base.txt" : "incoming.txt", "remote version");
			RevCommit previous = previousStash(client);
			localChanges(client);
			RevCommit original = head(client);
			byte[] index = index(client);
			Map<String, String> files = files(client);
			fetch(client);

			assertFalse(VCSCommits.pullRemote(client, incoming, info, null, (git, conflicts, handles, dryRun) -> {
				assertEquals(conflict, conflicts);
				assertTrue(dryRun);
				return !conflict;
			}));

			assertRecovered(client, original, index, files);
			assertRecoveryStash(client, previous);
			assertEquals(incoming, head(server));
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void analysisFailureRestoresExactLocalState(boolean runtime) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			RevCommit previous = previousStash(client);
			localChanges(client);
			RevCommit original = head(client);
			byte[] index = index(client);
			Map<String, String> files = files(client);
			fetch(client);
			Exception expected = runtime ? new IllegalStateException("analysis failed") : new IOException("analysis failed");

			Exception failure = assertThrows(Exception.class, () -> VCSCommits.pullRemote(client, incoming, info, null,
					(git, conflicts, handles, dryRun) -> {
						Files.writeString(path(client, "ignored/generated.txt"), "partial analysis");
						if (expected instanceof IOException io)
							throw io;
						throw (RuntimeException) expected;
					}));

			assertSame(expected, failure);
			assertEquals(0, failure.getSuppressed().length);
			assertRecovered(client, original, index, files);
			assertRecoveryStash(client, previous);
		}
	}

	@Test void refusedFastForwardOnlyMergeRestoresExactLocalState() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			RevCommit original = commit(client, "local.txt", "local commit");
			RevCommit previous = previousStash(client);
			localChanges(client);
			byte[] index = index(client);
			Map<String, String> files = files(client);
			client.getRepository().getConfig().setString("pull", null, "ff", "only");
			fetch(client);

			IOException failure = assertThrows(IOException.class, () -> VCSCommits.pullRemote(client, incoming, info, null,
					(git, conflicts, handles, dryRun) -> false));

			assertTrue(failure.getMessage().contains("Git merge failed"));
			assertEquals(0, failure.getSuppressed().length);
			assertRecovered(client, original, index, files);
			assertRecoveryStash(client, previous);
		}
	}

	@ParameterizedTest @ValueSource(strings = { "index", "untracked" })
	void restorationConflictAfterMergeRollsBackHeadFilesAndIndex(String conflict) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, conflict.equals("index") ? "base.txt" : "untracked.txt", "remote version");
			RevCommit previous = previousStash(client);
			localChanges(client);
			if (conflict.equals("index"))
				Files.writeString(path(client, "base.txt"), "remote version");
			RevCommit original = head(client);
			byte[] index = index(client);
			Map<String, String> files = files(client);
			fetch(client);

			IOException failure = assertThrows(IOException.class, () -> VCSCommits.pullRemote(client, incoming, info, null,
					(git, conflicts, handles, dryRun) -> {
						assertFalse(conflicts);
						return false;
					}));

			assertInstanceOf(StashApplyFailureException.class, failure.getCause());
			assertTrue(failure.getMessage().contains(client.stashList().call().iterator().next().name()));
			assertEquals(0, failure.getSuppressed().length);
			assertRecovered(client, original, index, files);
			assertEquals(incoming, head(server));
			assertRecoveryStash(client, previous, conflict.equals("index") ? "remote version" : "unstaged work");
		}
	}

	@Test void failedRecoveryReportsAndRetainsOriginalIndexFilesAndStash() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			RevCommit previous = previousStash(client);
			localChanges(client);
			byte[] index = index(client);
			fetch(client);
			Path lock = path(client, ".git/index.lock");
			IOException expected = new IOException("analysis failed");
			IOException failure;
			try {
				failure = assertThrows(IOException.class, () -> VCSCommits.pullRemote(client, incoming, info, null,
						(git, conflicts, handles, dryRun) -> {
							Files.createFile(lock);
							throw expected;
						}));
			} finally {
				Files.deleteIfExists(lock);
			}

			assertSame(expected, failure);
			assertEquals(1, failure.getSuppressed().length);
			String message = failure.getSuppressed()[0].getMessage();
			String template = L10N.t("dialog.vcs.merge_abort_restore_failed", "RECOVERY_PATH");
			int start = template.indexOf("RECOVERY_PATH");
			Path backup = Path.of(message.substring(start, message.length() - (template.length() - start - "RECOVERY_PATH".length())));
			try {
				assertTrue(backup.getFileName().toString().startsWith("mcreator-sync-"));
				assertArrayEquals(index, Files.readAllBytes(backup.resolve("git/index")));
				assertEquals("unstaged work", Files.readString(backup.resolve("files/base.txt")));
				assertEquals("untracked work", Files.readString(backup.resolve("files/untracked.txt")));
				assertRecoveryStash(client, previous);
			} finally {
				try (var paths = Files.walk(backup)) {
					for (Path file : paths.sorted(Comparator.reverseOrder()).toList())
						Files.delete(file);
				}
			}
		}
	}

	@Test void cleanPullDoesNotCreateStashesAndRunsThroughProgressTask() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			fetch(client);
			DialogProgressMonitor monitor = onSwingThread(() -> new DialogProgressMonitor(null, "Pull"));

			assertTrue(DialogProgressMonitor.runTask(monitor, "PullTest", () ->
					VCSCommits.pullRemote(client, incoming, info, monitor, (git, conflicts, handles, dryRun) -> false)));

			assertEquals(incoming, head(client));
			assertTrue(client.status().call().isClean());
			assertTrue(client.stashList().call().isEmpty());
		}
	}

	private Git server() throws Exception {
		Git git = Git.init().setInitialBranch("local").setDirectory(directory.resolve("server").toFile()).call();
		Files.writeString(path(git, "base.txt"), "base");
		Files.writeString(path(git, "staged-delete.txt"), "staged deletion base");
		Files.writeString(path(git, "unstaged-delete.txt"), "unstaged deletion base");
		commit(git, ".gitignore", "ignored/\n");
		return git;
	}

	private Git cloneRepository(Git server) throws Exception {
		return Git.cloneRepository().setURI(server.getRepository().getWorkTree().toURI().toString())
				.setDirectory(directory.resolve("client").toFile()).call();
	}

	private RevCommit previousStash(Git git) throws Exception {
		Files.writeString(path(git, "previous.txt"), "previous stash");
		return VCSCommits.shelveLocalChanges(git, info);
	}

	private void localChanges(Git git) throws Exception {
		Files.writeString(path(git, "base.txt"), "staged work");
		Files.writeString(path(git, "added.txt"), "staged addition");
		Files.delete(path(git, "staged-delete.txt"));
		git.add().addFilepattern(".").call();
		Files.writeString(path(git, "base.txt"), "unstaged work");
		Files.writeString(path(git, "added.txt"), "unstaged addition");
		Files.delete(path(git, "unstaged-delete.txt"));
		Files.writeString(path(git, "untracked.txt"), "untracked work");
		Files.createDirectory(path(git, "ignored"));
		Files.writeString(path(git, "ignored/generated.txt"), "ignored work");
	}

	private void assertLocalChanges(Git git) throws Exception {
		assertEquals("unstaged work", Files.readString(path(git, "base.txt")));
		assertEquals("unstaged addition", Files.readString(path(git, "added.txt")));
		assertEquals("untracked work", Files.readString(path(git, "untracked.txt")));
		assertEquals("ignored work", Files.readString(path(git, "ignored/generated.txt")));
		assertFalse(Files.exists(path(git, "staged-delete.txt")));
		assertFalse(Files.exists(path(git, "unstaged-delete.txt")));
		assertEquals("staged addition", new String(git.getRepository().open(
				git.getRepository().readDirCache().getEntry("added.txt").getObjectId()).getBytes(), StandardCharsets.UTF_8));
	}

	private void assertRecoveryStash(Git git, RevCommit previous) throws Exception {
		assertRecoveryStash(git, previous, "unstaged work");
	}

	private void assertRecoveryStash(Git git, RevCommit previous, String working) throws Exception {
		List<RevCommit> stashes = new ArrayList<>(git.stashList().call());
		assertEquals(2, stashes.size());
		assertEquals(previous, stashes.get(1));
		RevCommit stash = stashes.getFirst();
		assertEquals("staged work", text(git, stash.name() + "^2:base.txt"));
		assertEquals(working, text(git, stash.name() + ":base.txt"));
		assertEquals("untracked work", text(git, stash.name() + "^3:untracked.txt"));
		assertEquals("staged addition", text(git, stash.name() + "^2:added.txt"));
	}

	private void assertRecovered(Git git, RevCommit original, byte[] index, Map<String, String> files) throws Exception {
		assertEquals(original, head(git));
		assertArrayEquals(index, index(git));
		assertEquals(files, files(git));
		assertEquals(RepositoryState.SAFE, git.getRepository().getRepositoryState());
	}

	private Map<String, String> files(Git git) throws Exception {
		Path root = git.getRepository().getWorkTree().toPath();
		Map<String, String> files = new TreeMap<>();
		try (var paths = Files.walk(root)) {
			for (Path file : paths.filter(Files::isRegularFile).filter(file -> !file.startsWith(root.resolve(".git"))).toList())
				files.put(root.relativize(file).toString(), Files.readString(file));
		}
		return files;
	}

	private byte[] index(Git git) throws Exception {
		return Files.readAllBytes(git.getRepository().getIndexFile().toPath());
	}

	private String text(Git git, String revision) throws Exception {
		return new String(git.getRepository().open(git.getRepository().resolve(revision)).getBytes(), StandardCharsets.UTF_8);
	}

	private void fetch(Git git) throws Exception {
		git.fetch().setRemote("origin").call();
	}

	private RevCommit commit(Git git, String file, String content) throws Exception {
		Files.writeString(path(git, file), content);
		git.add().addFilepattern(".").call();
		return VCSCommits.commit(git, info).setMessage(file).call();
	}

	private RevCommit head(Git git) throws Exception {
		return git.log().setMaxCount(1).call().iterator().next();
	}

	private Path path(Git git, String file) {
		return git.getRepository().getWorkTree().toPath().resolve(file);
	}
}
