package net.mcreator.vcs.util;

import net.mcreator.vcs.workspace.VCSInfo;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class VCSRemoteSyncTest {

	@TempDir Path directory;
	private final VCSInfo info = new VCSInfo("", "", null, true);

	@Test void synchronizationUsesTrackedRemoteAndRemoteBranchWhenLocalNameDiffers() throws Exception {
		try (Git server = server(); Git client = Git.cloneRepository()
				.setURI(server.getRepository().getWorkTree().toURI().toString()).setRemote("team/server")
				.setDirectory(directory.resolve("client").toFile()).call()) {
			client.branchRename().setNewName("feature/local").call();
			client.getRepository().getConfig().setString("remote", "origin", "url", directory.resolve("missing").toUri().toString());
			RevCommit incoming = commit(server, "incoming.txt", "incoming");
			server.checkout().setCreateBranch(true).setName("parking").call();
			assertNotNull(VCSCommits.fetchAndMerge(client, info, null, null,
					(git, conflicts, handles, dryRun) -> false));
			assertEquals(incoming, client.getRepository().resolve("HEAD"));
			RevCommit outgoing = commit(client, "outgoing.txt", "outgoing");
			assertTrue(VCSBranches.push(client, VCSBranches.currentBranch(client), VCSBranches.syncTarget(client), null, null));
			assertEquals(outgoing, server.getRepository().resolve("refs/heads/local"));
			assertNull(server.getRepository().exactRef("refs/heads/feature/local"));
			assertEquals("feature/local", client.getRepository().getBranch());
			assertEquals("incoming", Files.readString(path(client, "incoming.txt")));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void cleanWorkspaceFetchesAndMergesRemoteCommits(boolean diverged) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit remote = commit(server, "remote.txt", "remote work");
			RevCommit local = diverged ? commit(client, "local.txt", "local work") : head(client);
			assertTrue(client.status().call().isClean());
			AtomicBoolean processed = new AtomicBoolean();

			var result = VCSCommits.fetchAndMerge(client, info, null, null, (git, conflicts, handles, dryRun) -> {
				assertFalse(conflicts);
				assertFalse(dryRun);
				assertEquals("remote work", Files.readString(path(git, "remote.txt")));
				processed.set(true);
				return false;
			});

			assertNotNull(result);
			assertTrue(VCSCommits.isAlreadyUpToDate(client, remote));
			assertTrue(processed.get());
			assertFalse(result.requiredCustomMergeHandler());
			assertEquals(remote, server.getRepository().resolve("HEAD"));
			assertTrue(client.status().call().isClean());
			assertEquals(RepositoryState.SAFE, client.getRepository().getRepositoryState());
			if (diverged) {
				assertEquals(2, head(client).getParentCount());
				assertEquals(local, head(client).getParent(0));
				assertEquals(remote, head(client).getParent(1));
				assertEquals("local work", Files.readString(path(client, "local.txt")));
			} else {
				assertEquals(remote, client.getRepository().resolve("HEAD"));
			}
		}
	}

	@Test void repeatedSyncDoesNotCreateCommitsOrReprocessIntegratedRemote() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit before = head(client);
			for (int i = 0; i < 2; i++) {
				assertNotNull(VCSCommits.fetchAndMerge(client, info, null, null,
						(git, conflicts, handles, dryRun) -> { fail("Already integrated remote"); return false; }));
				assertEquals(before, client.getRepository().resolve("HEAD"));
				assertTrue(client.status().call().isClean());
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void upToDateCheckDetectsIncomingCommitsWhenBehindOrDiverged(boolean diverged) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit remote = commit(server, "remote.txt", "remote work");
			RevCommit local = diverged ? commit(client, "local.txt", "local work") : head(client);
			client.fetch().setRemote("origin").call();

			assertFalse(VCSCommits.isAlreadyUpToDate(client, remote));

			assertEquals(local, client.getRepository().resolve("HEAD"));
			assertFalse(Files.exists(path(client, "remote.txt")));
			assertTrue(client.status().call().isClean());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void upToDateCheckPreservesLocalFilesAndIndexWhenEqualOrAhead(boolean ahead) throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit remote = head(server);
			RevCommit local = ahead ? commit(client, "local.txt", "local commit") : head(client);
			Files.writeString(path(client, "base.txt"), "staged work");
			client.add().addFilepattern("base.txt").call();
			Files.writeString(path(client, "base.txt"), "unstaged work");
			Files.writeString(path(client, "untracked.txt"), "untracked work");
			byte[] index = Files.readAllBytes(client.getRepository().getIndexFile().toPath());

			assertTrue(VCSCommits.isAlreadyUpToDate(client, remote));

			assertEquals(local, client.getRepository().resolve("HEAD"));
			assertEquals(remote, server.getRepository().resolve("HEAD"));
			assertArrayEquals(index, Files.readAllBytes(client.getRepository().getIndexFile().toPath()));
			assertEquals("unstaged work", Files.readString(path(client, "base.txt")));
			assertEquals("untracked work", Files.readString(path(client, "untracked.txt")));
			assertTrue(client.stashList().call().isEmpty());
			assertEquals(RepositoryState.SAFE, client.getRepository().getRepositoryState());
		}
	}

	@Test void failedFetchPreservesLocalCommitAndFiles() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			RevCommit local = commit(client, "local.txt", "keep local work");
			client.getRepository().getConfig().setString("remote", "origin", "url",
					directory.resolve("missing").toUri().toString());

			assertThrows(Exception.class, () -> VCSCommits.fetchAndMerge(client, info, null, null,
					(git, conflicts, handles, dryRun) -> { fail("Fetch failed"); return false; }));

			assertEquals(local, client.getRepository().resolve("HEAD"));
			assertEquals("keep local work", Files.readString(path(client, "local.txt")));
			assertTrue(client.status().call().isClean());
		}
	}

	@Test void abortAfterFetchAndPartialResolutionRestoresUnsyncedAndShelvedWork() throws Exception {
		try (Git server = server(); Git client = cloneRepository(server)) {
			commit(server, "base.txt", "remote");
			commit(server, "incoming.txt", "incoming");
			Files.writeString(path(client, "previous.txt"), "previous stash");
			RevCommit previous = VCSCommits.shelveLocalChanges(client, info);
			RevCommit original = head(client);
			Files.writeString(path(client, "base.txt"), "selected local");
			client.add().addFilepattern("base.txt").call();
			Files.writeString(path(client, "untracked.txt"), "excluded local");
			byte[] index = Files.readAllBytes(client.getRepository().getIndexFile().toPath());
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(client)) {
				VCSCommits.commit(client, info).setMessage("selected").call();
				RevCommit stash = VCSCommits.shelveLocalChanges(client, info);
				assertNotNull(stash);
				assertFalse(Files.exists(path(client, "untracked.txt")));
				assertThrows(SyncAbortedException.class, () -> VCSCommits.fetchAndMerge(client, info, null, null,
						(git, conflicts, handles, dryRun) -> {
							assertTrue(conflicts);
							assertEquals("incoming", Files.readString(path(client, "incoming.txt")));
							Files.writeString(path(client, "base.txt"), "partial resolution");
							throw new SyncAbortedException();
						}));
				backup.restore();
				backup.complete();
				VCSCommits.dropStash(client, stash);
			}
			assertEquals(original, client.getRepository().resolve("HEAD"));
			assertEquals("selected local", Files.readString(path(client, "base.txt")));
			assertEquals("excluded local", Files.readString(path(client, "untracked.txt")));
			assertFalse(Files.exists(path(client, "incoming.txt")));
			assertArrayEquals(index, Files.readAllBytes(client.getRepository().getIndexFile().toPath()));
			assertEquals(RepositoryState.SAFE, client.getRepository().getRepositoryState());
			assertEquals(java.util.List.of(previous), client.stashList().call());
		}
	}

	private Git server() throws Exception {
		Git git = Git.init().setInitialBranch("local").setDirectory(directory.resolve("server").toFile()).call();
		commit(git, "base.txt", "base");
		return git;
	}

	private Git cloneRepository(Git server) throws Exception {
		return Git.cloneRepository().setURI(server.getRepository().getWorkTree().toURI().toString())
				.setDirectory(directory.resolve("client").toFile()).call();
	}

	private RevCommit commit(Git git, String file, String content) throws Exception {
		Files.writeString(path(git, file), content);
		git.add().addFilepattern(".").call();
		return VCSCommits.commit(git, info).setMessage(file).call();
	}

	private Path path(Git git, String file) {
		return git.getRepository().getWorkTree().toPath().resolve(file);
	}

	private RevCommit head(Git git) throws Exception {
		return git.log().setMaxCount(1).call().iterator().next();
	}
}
