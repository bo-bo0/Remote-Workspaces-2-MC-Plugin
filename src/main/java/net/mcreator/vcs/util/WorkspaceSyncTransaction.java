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
import net.mcreator.vcs.workspace.VCSInfo;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.revwalk.RevCommit;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;

public class WorkspaceSyncTransaction implements AutoCloseable {

	private final Git git;
	private final Workspace workspace, originalData;
	private final File originalFile;
	private final String originalGenerator;
	private final WorkspaceSyncBackup backup;
	private RevCommit excluded;
	private boolean completed;

	public WorkspaceSyncTransaction(Git git, Workspace workspace) throws IOException {
		this.git = git;
		this.workspace = workspace;
		synchronized (workspace.getFileManager()) {
			originalData = WorkspaceFileManager.gson.fromJson(
					WorkspaceFileManager.gson.toJson(workspace, Workspace.class), Workspace.class);
			originalFile = workspace.getFileManager().getWorkspaceFile();
			originalGenerator = workspace.getGenerator().getGeneratorName();
			backup = new WorkspaceSyncBackup(git);
		}
	}

	public RevCommit shelveLocalChanges(VCSInfo info) throws GitAPIException {
		excluded = VCSCommits.shelveLocalChanges(git, info);
		return excluded;
	}

	Path backupDirectory() {
		return backup.directory();
	}

	public void complete(LocalChanges changes) throws IOException {
		try {
			if (excluded != null) {
				synchronized (workspace.getFileManager()) {
					LocalChangesBackup.restore(git, excluded, changes.workspacePath(), changes.generatedPaths(), false);
					CheckedWorkspaceIO.reload(workspace);
					VCSCommits.dropStash(git, excluded);
				}
			}
		} catch (GitAPIException ex) {
			throw new IOException(L10N.t("dialog.vcs.changes.restore_failed", excluded.getName()), ex);
		}
		completed = true;
		backup.complete();
	}

	@Override public void close() throws IOException {
		try (backup) {
			try {
				if (!completed) {
					backup.restore(workspace, originalData, originalFile, originalGenerator);
					VCSCommits.dropStash(git, excluded);
					backup.complete();
					completed = true;
				}
			} catch (Exception ex) {
				String message = L10N.t("dialog.vcs.merge_abort_restore_failed", backup.directory().toString());
				if (excluded != null)
					message += "\n" + L10N.t("dialog.vcs.changes.restore_failed", excluded.getName());
				throw new IOException(message, ex);
			}
		}
	}
}
