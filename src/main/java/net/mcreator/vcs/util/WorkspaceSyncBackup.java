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

import net.mcreator.ui.init.L10N;
import net.mcreator.workspace.Workspace;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.RepositoryState;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.List;

public class WorkspaceSyncBackup implements AutoCloseable {

	private static final List<String> METADATA = List.of("index", "ORIG_HEAD", "MERGE_HEAD", "MERGE_MSG",
			"MERGE_MODE", "AUTO_MERGE", "SQUASH_MSG");
	private final Git git;
	private final Path root, backup;
	private final String branch;
	private final ObjectId head;
	private final boolean detached;
	private boolean retain;

	public WorkspaceSyncBackup(Git git) throws IOException {
		this.git = git;
		if (git.getRepository().getRepositoryState() != RepositoryState.SAFE)
			throw new IOException("Finish the current Git operation before synchronizing");
		root = git.getRepository().getWorkTree().getCanonicalFile().toPath();
		branch = git.getRepository().getFullBranch();
		detached = !git.getRepository().exactRef(Constants.HEAD).isSymbolic();
		head = git.getRepository().resolve(Constants.HEAD);
		if (head == null && (detached || branch == null || !branch.startsWith(Constants.R_HEADS)))
			throw new IOException("Cannot back up an unborn HEAD without a local branch");
		backup = Files.createTempDirectory("mcreator-sync-").toRealPath();
		try {
			if (backup.startsWith(root))
				throw new IOException("Synchronization backup must be outside the workspace");
			Files.createDirectory(backup.resolve("files"));
			Files.createDirectory(backup.resolve("git"));
			Files.writeString(backup.resolve("head"), head == null ? "unborn" : head.name());
			Files.writeString(backup.resolve("branch"), branch);
			Files.walkFileTree(root, new SimpleFileVisitor<>() {
				@Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
						throws IOException {
					if (directory.equals(root.resolve(Constants.DOT_GIT)))
						return FileVisitResult.SKIP_SUBTREE;
					if (!directory.toRealPath().startsWith(root))
						throw new IOException("Directory is outside the workspace: " + directory);
					Files.createDirectories(saved(directory));
					return FileVisitResult.CONTINUE;
				}

				@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
					if (!file.equals(root.resolve(Constants.DOT_GIT))) {
						if (!attributes.isRegularFile() && !attributes.isSymbolicLink())
							throw new IOException("Unsupported workspace file: " + file);
						Files.copy(file, saved(file), LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
						copyPermissions(file, saved(file));
					}
					return FileVisitResult.CONTINUE;
				}
			});
			for (String name : METADATA) {
				Path file = git.getRepository().getDirectory().toPath().resolve(name);
				if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
					Files.copy(file, backup.resolve("git").resolve(name), StandardCopyOption.COPY_ATTRIBUTES);
					copyPermissions(file, backup.resolve("git").resolve(name));
				}
			}
		} catch (IOException | RuntimeException ex) {
			try {
				close();
			} catch (IOException cleanupFailure) {
				ex.addSuppressed(cleanupFailure);
			}
			throw ex;
		}
		retain = true;
	}

	Path directory() {
		return backup;
	}

	public void complete() {
		retain = false;
	}

	public void restore(Workspace workspace, Workspace data, File file, String generator) throws IOException {
		try {
			synchronized (workspace.getFileManager()) {
				checkWorkingBranch();
				workspace.loadStoredDataFrom(data);
				if (!file.equals(workspace.getFileManager().getWorkspaceFile()))
					workspace.bindToNewWorkspaceFile(file);
				synchronized (workspace.getFileManager()) {
					restore();
					CheckedWorkspaceIO.reload(workspace);
					workspace.switchGenerator(generator);
				}
			}
		} catch (IOException | RuntimeException ex) {
			retain = true;
			throw new IOException(L10N.t("dialog.vcs.merge_abort_restore_failed", backup.toString()), ex);
		}
	}

	public void restore() throws IOException {
		retain = true;
		try {
			checkWorkingBranch();
			var index = git.getRepository().lockDirCache();
			try {
				restoreFilesAndGit();
			} finally {
				index.unlock();
			}
		} catch (IOException | RuntimeException ex) {
			throw new IOException(L10N.t("dialog.vcs.merge_abort_restore_failed", backup.toString()), ex);
		}
	}

	private void checkWorkingBranch() throws IOException {
		if (detached != !git.getRepository().exactRef(Constants.HEAD).isSymbolic()
				|| !detached && !branch.equals(git.getRepository().getFullBranch()))
			throw new IOException("The working branch changed during synchronization");
	}

	private void restoreFilesAndGit() throws IOException {
		Files.walkFileTree(root, new SimpleFileVisitor<>() {
			@Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
					throws IOException {
				if (directory.equals(root.resolve(Constants.DOT_GIT)))
					return FileVisitResult.SKIP_SUBTREE;
				if (!directory.toRealPath().startsWith(root))
					throw new IOException("Directory is outside the workspace: " + directory);
				return FileVisitResult.CONTINUE;
			}

			@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (!file.equals(root.resolve(Constants.DOT_GIT))
						&& (!Files.exists(saved(file), LinkOption.NOFOLLOW_LINKS)
						|| Files.isDirectory(saved(file), LinkOption.NOFOLLOW_LINKS)
						|| Files.isSymbolicLink(file)))
					Files.delete(file);
				return FileVisitResult.CONTINUE;
			}

			@Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
				if (failure != null)
					throw failure;
				if (!Files.isDirectory(saved(directory), LinkOption.NOFOLLOW_LINKS))
					Files.delete(directory);
				return FileVisitResult.CONTINUE;
			}
		});
		Path files = backup.resolve("files");
		Files.walkFileTree(files, new SimpleFileVisitor<>() {
			@Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
					throws IOException {
				Files.createDirectories(root.resolve(files.relativize(directory)));
				return FileVisitResult.CONTINUE;
			}

			@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				restoreFile(file, root.resolve(files.relativize(file)));
				return FileVisitResult.CONTINUE;
			}
		});
		restoreHead();
		for (String name : METADATA) {
			Path saved = backup.resolve("git").resolve(name);
			Path destination = git.getRepository().getDirectory().toPath().resolve(name);
			if (Files.exists(saved))
				restoreFile(saved, destination);
			else
				Files.deleteIfExists(destination);
		}
	}

	private void restoreHead() throws IOException {
		ObjectId current = git.getRepository().resolve(Constants.HEAD);
		if (head != null) {
			RefUpdate update = git.getRepository().updateRef(Constants.HEAD);
			update.setExpectedOldObjectId(current);
			update.setNewObjectId(head);
			checkRefUpdate(update.forceUpdate());
		} else if (current != null) {
			// JGit requires HEAD to be detached before deleting the newly created working branch.
			RefUpdate detach = git.getRepository().updateRef(Constants.HEAD, true);
			detach.setExpectedOldObjectId(current);
			detach.setNewObjectId(current);
			checkRefUpdate(detach.forceUpdate());
			try {
				RefUpdate delete = git.getRepository().updateRef(branch);
				delete.setExpectedOldObjectId(current);
				delete.setForceUpdate(true);
				checkRefUpdate(delete.delete());
			} finally {
				checkRefUpdate(git.getRepository().updateRef(Constants.HEAD, true).link(branch));
			}
		}
	}

	private static void checkRefUpdate(RefUpdate.Result result) throws IOException {
		if (result != RefUpdate.Result.FORCED && result != RefUpdate.Result.NO_CHANGE
				&& result != RefUpdate.Result.FAST_FORWARD && result != RefUpdate.Result.NEW)
			throw new IOException("Failed to restore local HEAD: " + result);
	}

	private Path saved(Path file) {
		return backup.resolve("files").resolve(root.relativize(file));
	}

	private static void restoreFile(Path source, Path destination) throws IOException {
		if (!Files.isSymbolicLink(source) && Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
				&& Files.mismatch(source, destination) == -1) {
			copyPermissions(source, destination);
			return;
		}
		Path temporary = Files.createTempFile(destination.getParent(), ".vcs-restore-", ".tmp");
		try {
			Files.copy(source, temporary, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING,
					StandardCopyOption.COPY_ATTRIBUTES);
			copyPermissions(source, temporary);
			try {
				Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException ex) {
				Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static void copyPermissions(Path source, Path destination) throws IOException {
		if (Files.isSymbolicLink(source))
			return;
		PosixFileAttributeView permissions = Files.getFileAttributeView(source, PosixFileAttributeView.class);
		if (permissions != null)
			Files.setPosixFilePermissions(destination, permissions.readAttributes().permissions());
		AclFileAttributeView acl = Files.getFileAttributeView(source, AclFileAttributeView.class);
		if (acl != null)
			Files.getFileAttributeView(destination, AclFileAttributeView.class).setAcl(acl.getAcl());
	}

	@Override public void close() throws IOException {
		if (retain)
			return;
		Files.walkFileTree(backup, new SimpleFileVisitor<>() {
			@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (!attributes.isSymbolicLink()) {
					DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class,
							LinkOption.NOFOLLOW_LINKS);
					if (dos != null && dos.readAttributes().isReadOnly())
						dos.setReadOnly(false);
				}
				Files.delete(file);
				return FileVisitResult.CONTINUE;
			}

			@Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
				if (failure != null)
					throw failure;
				Files.delete(directory);
				return FileVisitResult.CONTINUE;
			}
		});
	}
}
