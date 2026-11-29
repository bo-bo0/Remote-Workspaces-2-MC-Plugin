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
