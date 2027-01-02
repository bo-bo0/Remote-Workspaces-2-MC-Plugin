package net.mcreator.vcs.util;

import net.mcreator.vcs.SwingTestSupport;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceSyncBackupTest extends SwingTestSupport {

	@TempDir Path root;

	@Test void closingIncompleteSyncRetainsCheckpointUntilExplicitCompletion() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("original.txt"), "original bytes");
			commit(git);
			WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git);
			Path saved = backup.directory();
			try {
				Files.writeString(root.resolve("original.txt"), "partial sync");
				backup.close();
				assertEquals("original bytes", Files.readString(saved.resolve("files/original.txt")));
				backup.restore();
				assertEquals("original bytes", Files.readString(root.resolve("original.txt")));
			} finally {
				backup.complete();
				backup.close();
			}
			assertFalse(Files.exists(saved));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void unbornCheckpointRestoresOriginalBranchFilesAndOptionalIndex(boolean staged) throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve(".gitignore"), "ignored/\n");
			Files.writeString(root.resolve("workspace.txt"), "staged original");
			if (staged)
				git.add().addFilepattern(".").call();
			Files.writeString(root.resolve("workspace.txt"), "working original");
			Files.writeString(root.resolve("untracked.txt"), "untracked original");
			Files.createDirectory(root.resolve("ignored"));
			Files.writeString(root.resolve("ignored/generated.txt"), "ignored original");
			byte[] index = staged ? Files.readAllBytes(root.resolve(".git/index")) : null;
			byte[] symbolicHead = Files.readAllBytes(root.resolve(".git/HEAD"));
			Map<String, String> originalFiles = files();
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				assertNull(git.getRepository().resolve(Constants.HEAD));
				RevCommit first = commit(git);
				git.getRepository().getRefDatabase().packRefs(
						org.eclipse.jgit.lib.NullProgressMonitor.INSTANCE, git.packRefs().setAll(true));
				assertTrue(Files.readString(root.resolve(".git/packed-refs")).contains("refs/heads/local"));
				Files.writeString(root.resolve("workspace.txt"), "partial generation");
				Files.delete(root.resolve("untracked.txt"));
				Files.writeString(root.resolve("created.txt"), "created during sync");
				Files.writeString(root.resolve("ignored/generated.txt"), "regenerated");
				git.getRepository().writeMergeHeads(List.of(first));
				git.getRepository().writeMergeCommitMsg("partial merge");
				backup.restore();
				backup.complete();
				assertNull(git.getRepository().resolve(Constants.HEAD));
				assertNull(git.getRepository().exactRef("refs/heads/local"));
				assertEquals("refs/heads/local", git.getRepository().exactRef(Constants.HEAD).getTarget().getName());
				assertArrayEquals(symbolicHead, Files.readAllBytes(root.resolve(".git/HEAD")));
				assertEquals(originalFiles, files());
				if (staged)
					assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index")));
				else
					assertFalse(Files.exists(root.resolve(".git/index"), LinkOption.NOFOLLOW_LINKS));
				assertEquals(RepositoryState.SAFE, git.getRepository().getRepositoryState());
				assertEquals(0, commit(git).getParentCount());
			}
		}
	}

	@Test void restoringUnchangedUnbornCheckpointDoesNotCreateAnIndexOrBranch() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("workspace.txt"), "original");
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				Files.writeString(root.resolve("workspace.txt"), "generated");
				backup.restore();
				backup.complete();
				backup.restore();
				backup.complete();
			}
			assertEquals("original", Files.readString(root.resolve("workspace.txt")));
			assertNull(git.getRepository().resolve(Constants.HEAD));
			assertFalse(Files.exists(root.resolve(".git/index")));
			assertTrue(git.getRepository().exactRef(Constants.HEAD).isSymbolic());
		}
	}

	@Test void unbornRestorePreservesHistoryOnOtherBranches() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("workspace.txt"), "existing history");
			RevCommit existing = commit(git);
			git.getRepository().updateRef(Constants.HEAD, true).link("refs/heads/initial");
			assertNull(git.getRepository().resolve(Constants.HEAD));
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				assertEquals(0, commit(git).getParentCount());
				backup.restore();
				backup.complete();
			}
			assertNull(git.getRepository().resolve(Constants.HEAD));
			assertEquals("refs/heads/initial", git.getRepository().getFullBranch());
			assertEquals(existing, git.getRepository().resolve("refs/heads/local"));
			assertEquals("existing history", Files.readString(root.resolve("workspace.txt")));
		}
	}

	@Test void closingSuccessfulFirstSyncKeepsInitialCommit() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("workspace.txt"), "initial workspace");
			RevCommit first;
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				first = commit(git);
				backup.complete();
			}
			assertEquals(first, git.getRepository().resolve(Constants.HEAD));
			assertEquals(0, first.getParentCount());
			assertTrue(git.status().call().isClean());
		}
	}

	@Test void failedUnbornBranchRestoreKeepsSymbolicHeadAndCanBeRetried() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("workspace.txt"), "original");
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				RevCommit first = commit(git);
				Path lock = root.resolve(".git/refs/heads/local.lock");
				Files.createFile(lock);
				try {
					assertThrows(IOException.class, backup::restore);
					assertEquals("refs/heads/local", git.getRepository().getFullBranch());
					assertEquals(first, git.getRepository().resolve(Constants.HEAD));
					backup.close();
				} finally {
					Files.delete(lock);
				}
				backup.restore();
				backup.complete();
				assertNull(git.getRepository().resolve(Constants.HEAD));
				assertEquals("original", Files.readString(root.resolve("workspace.txt")));
				assertFalse(Files.exists(root.resolve(".git/index")));
			}
		}
	}

	@Test void unbornRestoreRefusesAnotherWorkingBranch() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("workspace.txt"), "original");
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				RevCommit first = commit(git);
				git.checkout().setName("other").setCreateBranch(true).call();
				Files.writeString(root.resolve("workspace.txt"), "other branch work");
				assertThrows(IOException.class, backup::restore);
				assertEquals("other branch work", Files.readString(root.resolve("workspace.txt")));
				assertEquals(first, git.getRepository().resolve(Constants.HEAD));
				git.checkout().setName("local").call();
				backup.restore();
				backup.complete();
				assertNull(git.getRepository().resolve(Constants.HEAD));
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void restoreRecoversFilesIndexAndHeadAfterPartialSync(boolean detached) throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve(".gitignore"), "ignored/\n");
			Files.writeString(root.resolve("tracked.txt"), "base");
			Files.writeString(root.resolve("removed.txt"), "keep");
			Files.createDirectory(root.resolve("directory"));
			Files.writeString(root.resolve("directory/nested.txt"), "nested");
			RevCommit original = commit(git);
			if (detached)
				git.checkout().setName(original.name()).call();
			Files.writeString(root.resolve("tracked.txt"), "staged");
			git.add().addFilepattern("tracked.txt").call();
			Files.writeString(root.resolve("tracked.txt"), "unstaged");
			Files.writeString(root.resolve("untracked.txt"), "untracked");
			Files.createDirectory(root.resolve("ignored"));
			Files.writeString(root.resolve("ignored/generated.txt"), "ignored original");
			byte[] index = Files.readAllBytes(git.getRepository().getIndexFile().toPath());
			Map<String, String> files = files();
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				commit(git);
				Files.delete(root.resolve("removed.txt"));
				Files.move(root.resolve("tracked.txt"), root.resolve("renamed.txt"));
				Files.delete(root.resolve("directory/nested.txt"));
				Files.delete(root.resolve("directory"));
				Files.writeString(root.resolve("directory"), "file instead of directory");
				Files.createDirectory(root.resolve("removed.txt"));
				Files.writeString(root.resolve("removed.txt/new.txt"), "new");
				Files.writeString(root.resolve("ignored/generated.txt"), "regenerated");
				Files.writeString(root.resolve("ignored/new.txt"), "generated");
				git.getRepository().writeMergeHeads(java.util.List.of(original));
				git.getRepository().writeMergeCommitMsg("partial merge");
				backup.restore();
				backup.complete();
			}
			assertEquals(files, files());
			assertArrayEquals(index, Files.readAllBytes(git.getRepository().getIndexFile().toPath()));
			assertEquals(original, git.getRepository().resolve(Constants.HEAD));
			assertEquals(RepositoryState.SAFE, git.getRepository().getRepositoryState());
			assertTrue(git.status().call().getChanged().contains("tracked.txt"));
			assertTrue(git.status().call().getModified().contains("tracked.txt"));
			assertTrue(git.status().call().getUntracked().contains("untracked.txt"));
		}
	}

	@Test void closingSuccessfulSyncKeepsAppliedChanges() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("file.txt"), "before");
			commit(git);
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				Files.writeString(root.resolve("file.txt"), "after");
				backup.complete();
			}
			assertEquals("after", Files.readString(root.resolve("file.txt")));
		}
	}

	@Test void rollbackPreservesPrivateFilePermissionsAndCleansReadOnlyBackup() throws Exception {
		try (Git git = repository()) {
			Path file = root.resolve("private.txt");
			Files.writeString(file, "private original");
			commit(git);
			AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
			PosixFileAttributeView posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
			if (acl != null)
				acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(Files.getOwner(file))
						.setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
			if (posix != null)
				Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
			var expectedAcl = acl != null ? acl.getAcl() : null;
			var expectedPermissions = posix != null ? posix.readAttributes().permissions() : null;
			Path readOnly = root.resolve("readonly.txt");
			Files.writeString(readOnly, "read only");
			DosFileAttributeView dos = Files.getFileAttributeView(readOnly, DosFileAttributeView.class);
			if (dos != null)
				dos.setReadOnly(true);
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				Files.delete(file);
				Files.writeString(file, "partial");
				backup.restore();
				backup.complete();
				assertEquals("private original", Files.readString(file));
				if (acl != null)
					assertEquals(expectedAcl, Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl());
				if (posix != null)
					assertEquals(expectedPermissions, Files.getPosixFilePermissions(file));
			} finally {
				if (dos != null)
					dos.setReadOnly(false);
			}
		}
	}

	@Test void failedRollbackRetainsBackupAndCanBeRetried() throws Exception {
		try (Git git = repository()) {
			Files.writeString(root.resolve("file.txt"), "before");
			commit(git);
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				Files.writeString(root.resolve("file.txt"), "partial");
				Path lock = git.getRepository().getIndexFile().toPath().resolveSibling("index.lock");
				Files.createFile(lock);
				try {
					IOException failure = assertThrows(IOException.class, backup::restore);
					assertTrue(failure.getMessage().contains("mcreator-sync-"));
					assertEquals("partial", Files.readString(root.resolve("file.txt")));
					backup.close();
				} finally {
					Files.delete(lock);
				}
				backup.restore();
				backup.complete();
				assertEquals("before", Files.readString(root.resolve("file.txt")));
			}
		}
	}

	private Git repository() throws Exception {
		Git git = Git.init().setDirectory(root.toFile()).setInitialBranch("local").call();
		git.getRepository().getConfig().setString("user", null, "name", "Test");
		git.getRepository().getConfig().setString("user", null, "email", "test@example.com");
		return git;
	}

	private RevCommit commit(Git git) throws Exception {
		git.add().addFilepattern(".").call();
		return git.commit().setMessage("test").call();
	}

	private Map<String, String> files() throws IOException {
		Map<String, String> files = new TreeMap<>();
		try (var paths = Files.walk(root)) {
			for (Path path : paths.filter(Files::isRegularFile)
					.filter(path -> !path.startsWith(root.resolve(".git"))).toList())
				files.put(root.relativize(path).toString(), Files.readString(path));
		}
		return files;
	}
}
