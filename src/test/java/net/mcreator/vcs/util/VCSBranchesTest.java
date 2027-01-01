package net.mcreator.vcs.util;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.PushResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VCSBranchesTest {
	@TempDir Path directory;
	@TempDir Path remoteDirectory;

	@ParameterizedTest
	@ValueSource(strings = { "origin", "team/server" })
	void creatingAndPublishingBranchTracksItsOwnRemoteBranch(String remoteName) throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, remoteName);
			VCSBranches.push(git, "local", new VCSBranches.RemoteBranch(remoteName, "refs/heads/local"), null, null);
			git.getRepository().getConfig().setString("branch", null, "autoSetupMerge", "always");
			Files.writeString(directory.resolve("workspace.txt"), "staged work");
			git.add().addFilepattern(".").call();
			Files.writeString(directory.resolve("workspace.txt"), "unsaved work");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));

			assertEquals(remoteName, VCSBranches.create(git, "feature/test"));
			var config = git.getRepository().getConfig();
			assertNull(config.getString("branch", "feature/test", "remote"));
			assertNull(config.getString("branch", "feature/test", "merge"));
			assertTrue(VCSBranches.push(git, "feature/test",
					new VCSBranches.RemoteBranch(remoteName, "refs/heads/feature/test"), null, null));
			config.load();
			assertEquals(remoteName, config.getString("branch", "feature/test", "remote"));
			assertEquals("refs/heads/feature/test", config.getString("branch", "feature/test", "merge"));
			assertFalse(VCSBranches.push(git, "feature/test", VCSBranches.syncTarget(git), null, null));
			assertEquals(base, server.getRepository().resolve("refs/heads/feature/test"));
			assertEquals(base, git.getRepository().resolve("HEAD"));
			assertEquals("unsaved work", Files.readString(directory.resolve("workspace.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	@Test void failedPublicationLeavesNewBranchUntrackedAndKeepsRemoteCommits() throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, "team");
			VCSBranches.create(git, "feature");
			var target = new VCSBranches.RemoteBranch("team", "refs/heads/feature");
			VCSBranches.push(git, "feature", target, null, null);
			RevCommit remote = commit(git, "remote");
			VCSBranches.push(git, "feature", target, null, null);
			git.checkout().setName("local").call();
			VCSBranches.create(git, "other");
			commit(git, "local");
			assertThrows(IOException.class, () -> VCSBranches.push(git, "other", target, null, null));
			assertNull(git.getRepository().getConfig().getString("branch", "other", "merge"));
			assertEquals(remote, server.getRepository().resolve("refs/heads/feature"));
			assertEquals(base, git.getRepository().resolve("refs/heads/local"));
		}
	}

	@Test void failedTrackingSaveReportsPublishedBranchAndAllowsRetry() throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, "team");
			VCSBranches.create(git, "feature");
			var target = new VCSBranches.RemoteBranch("team", "refs/heads/feature");
			Path lock = directory.resolve(".git/config.lock");
			Files.writeString(lock, "locked");
			IOException failure = assertThrows(IOException.class, () -> VCSBranches.push(git, "feature", target, null, null));
			assertTrue(failure.getMessage().contains("Remote update succeeded"));
			assertEquals(base, server.getRepository().resolve("refs/heads/feature"));
			assertEquals("feature", git.getRepository().getBranch());
			assertNull(git.getRepository().getConfig().getString("branch", "feature", "merge"));
			Files.delete(lock);
			assertFalse(VCSBranches.push(git, "feature", target, null, null));
			git.getRepository().getConfig().load();
			assertEquals(target, VCSBranches.syncTarget(git));
		}
	}

	@Test void remoteSelectionUsesTrackingThenOriginOrSoleRemoteAndRejectsAmbiguity() throws Exception {
		try (Git git = repository(); Git server = server()) {
			commit(git, "base");
			assertNull(VCSBranches.remote(git));
			addRemote(git, server, "team/server");
			assertEquals("team/server", VCSBranches.remote(git));
			addRemote(git, server, "other");
			assertThrows(IOException.class, () -> VCSBranches.create(git, "ambiguous"));
			assertNull(git.getRepository().exactRef("refs/heads/ambiguous"));
			addRemote(git, server, "origin");
			assertEquals("origin", VCSBranches.remote(git));
			var config = git.getRepository().getConfig();
			config.setString("branch", "local", "remote", "team/server");
			config.setString("branch", "local", "merge", "refs/heads/different/name");
			assertEquals(new VCSBranches.RemoteBranch("team/server", "refs/heads/different/name"), VCSBranches.syncTarget(git));
			assertEquals("team/server", VCSBranches.create(git, "feature"));
			git.checkout().setName("local").call();
			config.setString("branch", "local", "remote", "missing");
			assertThrows(IOException.class, () -> VCSBranches.syncTarget(git));
			config.setString("branch", "local", "remote", ".");
			assertThrows(IOException.class, () -> VCSBranches.syncTarget(git));
		}
	}

	@Test void reloadFetchesAndPrunesEveryRemoteUsingItsFetchMapping() throws Exception {
		try (Git git = repository(); Git server = server(); Git other = Git.init().setBare(true)
				.setDirectory(remoteDirectory.resolve("other-server").toFile()).call()) {
			RevCommit head = commit(git, "base");
			addRemote(git, server, "team/server");
			addRemote(git, other, "other");
			git.getRepository().getConfig().setString("remote", "other", "fetch", "+refs/heads/*:refs/remotes/custom/*");
			VCSCommits.checkPushResults(git.push().setRemote("team/server").add("local").call());
			VCSCommits.checkPushResults(git.push().setRemote("other").add("local").call());
			VCSBranches.fetchAll(git, null, null);
			assertEquals(head, git.getRepository().resolve("refs/remotes/team/server/local"));
			assertEquals(head, git.getRepository().resolve("refs/remotes/custom/local"));
			var ref = other.getRepository().updateRef("refs/heads/local");
			ref.setForceUpdate(true);
			ref.delete();
			VCSBranches.fetchAll(git, null, null);
			assertNull(git.getRepository().exactRef("refs/remotes/custom/local"));
			assertEquals(head, git.getRepository().resolve("HEAD"));
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "origin", "team/server" })
	void renameMovesTrackedRemoteAndPreservesLocalWork(String remoteName) throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, remoteName);
			VCSBranches.push(git, "local", new VCSBranches.RemoteBranch(remoteName, "refs/heads/old/name"), null, null);
			RevCommit head = commit(git, "ahead");
			Files.writeString(directory.resolve("workspace.txt"), "staged work");
			git.add().addFilepattern(".").call();
			Files.writeString(directory.resolve("workspace.txt"), "unsaved work");
			Files.writeString(directory.resolve("untracked.txt"), "untracked work");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			VCSBranches.rename(git, "feature/new", null, null);
			assertNull(server.getRepository().exactRef("refs/heads/old/name"));
			assertEquals(head, server.getRepository().resolve("refs/heads/feature/new"));
			assertNull(git.getRepository().exactRef("refs/heads/local"));
			assertNull(git.getRepository().exactRef("refs/remotes/" + remoteName + "/old/name"));
			assertEquals("feature/new", git.getRepository().getBranch());
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertEquals(new VCSBranches.RemoteBranch(remoteName, "refs/heads/feature/new"), VCSBranches.syncTarget(git));
			assertEquals("unsaved work", Files.readString(directory.resolve("workspace.txt")));
			assertEquals("untracked work", Files.readString(directory.resolve("untracked.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
			assertNotEquals(base, head);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "collision", "incoming", "rejected", "race", "target-race", "no-atomic" })
	void failedRenamePreservesRemoteHistoryAndRestoresLocalName(String failure) throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, "team");
			VCSBranches.push(git, "local", new VCSBranches.RemoteBranch("team", "refs/heads/old"), null, null);
			RevCommit newer = commit(git, "newer");
			if (failure.equals("incoming")) {
				VCSBranches.push(git, "local", VCSBranches.syncTarget(git), null, null);
				git.checkout().setCreateBranch(true).setName("behind").setStartPoint(base).call();
				git.getRepository().getConfig().setString("branch", "behind", "remote", "team");
				git.getRepository().getConfig().setString("branch", "behind", "merge", "refs/heads/old");
			} else if (failure.equals("collision")) {
				VCSCommits.checkPushResults(git.push().setRemote("team")
						.setRefSpecs(new RefSpec("refs/heads/local:refs/heads/new")).call());
			} else if (failure.equals("rejected")) {
				server.getRepository().getConfig().setBoolean("receive", null, "denyDeletes", true);
				server.getRepository().getConfig().save();
			}
			Git operation = new Git(git.getRepository()) {
				@Override public PushCommand push() {
					if (failure.equals("no-atomic"))
						return new PushCommand(git.getRepository()) {
							@Override public Iterable<PushResult> call() throws TransportException {
								assertTrue(isAtomic());
								throw new TransportException("Atomic push is not supported");
							}
						};
					if (!failure.equals("race") && !failure.equals("target-race"))
						return super.push();
					try {
						String spec = failure.equals("race") ? "refs/heads/new:refs/heads/old"
								: "refs/remotes/team/old:refs/heads/new";
						VCSCommits.checkPushResults(git.push().setRemote("team").setRefSpecs(new RefSpec(spec)).call());
					} catch (Exception ex) {
						throw new IllegalStateException(ex);
					}
					return super.push();
				}
			};
			String before = git.getRepository().getBranch();
			ObjectId head = git.getRepository().resolve("HEAD");
			Files.writeString(directory.resolve("workspace.txt"), "keep local work");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			assertThrows(Exception.class, () -> VCSBranches.rename(operation, "new", null, null));
			assertEquals(before, git.getRepository().getBranch());
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertEquals("refs/heads/old", git.getRepository().getConfig().getString("branch", before, "merge"));
			assertEquals(failure.equals("incoming") || failure.equals("race") ? newer : base,
					server.getRepository().resolve("refs/heads/old"));
			assertEquals(failure.equals("collision") ? newer : failure.equals("target-race") ? base : null,
					server.getRepository().resolve("refs/heads/new"));
			assertEquals("keep local work", Files.readString(directory.resolve("workspace.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	@Test void localOnlyRenameDoesNotPublishAndDetachedOperationsFailWithoutChanges() throws Exception {
		try (Git git = repository(); Git server = server()) {
			RevCommit base = commit(git, "base");
			addRemote(git, server, "team");
			VCSBranches.rename(git, "renamed", null, null);
			assertEquals("renamed", git.getRepository().getBranch());
			assertNull(server.getRepository().exactRef("refs/heads/renamed"));
			git.checkout().setName(base.name()).call();
			assertThrows(IOException.class, () -> VCSBranches.create(git, "feature"));
			assertThrows(IOException.class, () -> VCSBranches.rename(git, "other", null, null));
			assertThrows(IOException.class, () -> VCSBranches.syncTarget(git));
			assertEquals(base, git.getRepository().resolve("HEAD"));
		}
	}

	private Git server() throws Exception {
		return Git.init().setBare(true).setDirectory(remoteDirectory.resolve("server").toFile()).call();
	}

	private void addRemote(Git git, Git server, String remote) throws Exception {
		git.remoteAdd().setName(remote).setUri(new URIish(server.getRepository().getDirectory().toURI().toString())).call();
	}

	@Test void checkoutUsesSelectedRemoteRefAndKeepsCompleteBranchName() throws Exception {
		try (Git git = repository()) {
			RevCommit selected = commit(git, "selected");
			RevCommit unrelated = commit(git, "unrelated");
			git.branchCreate().setName("test").call();
			var config = git.getRepository().getConfig();
			config.setString("remote", "origin", "url", "file:///unused");
			config.setString("remote", "origin", "fetch", "+refs/heads/*:refs/remotes/origin/*");
			var remote = git.getRepository().updateRef("refs/remotes/origin/feature/test");
			remote.setNewObjectId(selected);
			remote.update();
			var fetchHead = git.getRepository().updateRef("FETCH_HEAD");
			fetchHead.setNewObjectId(unrelated);
			fetchHead.update();
			VCSBranches.checkout(git, "refs/remotes/origin/feature/test");
			assertEquals("feature/test", git.getRepository().getBranch());
			assertEquals(selected, git.getRepository().resolve("HEAD"));
			assertEquals(unrelated, git.getRepository().resolve("refs/heads/test"));
			assertEquals("origin", config.getString("branch", "feature/test", "remote"));
			assertEquals("refs/heads/feature/test", config.getString("branch", "feature/test", "merge"));
		}
	}

	@Test void failedCheckoutPreservesUncommittedWorkAndCurrentBranch() throws Exception {
		try (Git git = repository()) {
			RevCommit base = commit(git, "base");
			git.branchCreate().setName("feature/test").call();
			RevCommit local = commit(git, "local");
			Files.writeString(directory.resolve("workspace.txt"), "unsaved work");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			assertThrows(Exception.class, () -> VCSBranches.checkout(git, "refs/heads/missing"));
			assertThrows(Exception.class, () -> VCSBranches.checkout(git, "refs/heads/feature/test"));
			assertEquals("local", git.getRepository().getBranch());
			assertEquals(local, git.getRepository().resolve("HEAD"));
			assertEquals(base, git.getRepository().resolve("refs/heads/feature/test"));
			assertEquals("unsaved work", Files.readString(directory.resolve("workspace.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "origin", "team/server" })
	void remoteDeletionUsesCompleteBranchAndSelectedRemote(String remoteName) throws Exception {
		try (Git git = repository(); Git server = Git.init().setBare(true)
				.setDirectory(directory.resolve("server").toFile()).call()) {
			RevCommit head = commit(git, "base");
			git.remoteAdd().setName(remoteName).setUri(new URIish(server.getRepository().getDirectory().toURI().toString())).call();
			VCSCommits.checkPushResults(git.push().setRemote(remoteName).setRefSpecs(
					new RefSpec("refs/heads/local:refs/heads/feature/test"),
					new RefSpec("refs/heads/local:refs/heads/test")).call());
			git.fetch().setRemote(remoteName).call();
			Files.writeString(directory.resolve("workspace.txt"), "keep local work");
			VCSBranches.delete(git, git.getRepository().exactRef("refs/remotes/" + remoteName + "/feature/test"), null, null);
			assertNull(server.getRepository().exactRef("refs/heads/feature/test"));
			assertEquals(head, server.getRepository().resolve("refs/heads/test"));
			assertNull(git.getRepository().exactRef("refs/remotes/" + remoteName + "/feature/test"));
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertEquals("keep local work", Files.readString(directory.resolve("workspace.txt")));
		}
	}

	@Test void deletionPreservesActiveBranchFilesAndIndexOnSuccessAndFailure() throws Exception {
		try (Git git = repository()) {
			RevCommit head = commit(git, "base");
			git.branchCreate().setName("other").call();
			Files.writeString(directory.resolve("workspace.txt"), "staged work");
			git.add().addFilepattern(".").call();
			Files.writeString(directory.resolve("workspace.txt"), "unstaged work");
			Files.writeString(directory.resolve("new.txt"), "untracked work");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			VCSBranches.deleteLocal(git, "refs/heads/other");
			assertNull(git.getRepository().exactRef("refs/heads/other"));
			assertThrows(Exception.class, () -> VCSBranches.deleteLocal(git, "refs/heads/local"));
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertEquals("unstaged work", Files.readString(directory.resolve("workspace.txt")));
			assertEquals("untracked work", Files.readString(directory.resolve("new.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	private Git repository() throws Exception {
		return Git.init().setInitialBranch("local").setDirectory(directory.toFile()).call();
	}

	private RevCommit commit(Git git, String text) throws Exception {
		Files.writeString(directory.resolve("workspace.txt"), text);
		git.add().addFilepattern(".").call();
		return git.commit().setMessage(text).setAuthor("Test", "test@example.com")
				.setCommitter("Test", "test@example.com").call();
	}
}
