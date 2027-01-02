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

import net.mcreator.generator.Generator;
import net.mcreator.generator.setup.WorkspaceGeneratorSetup;
import net.mcreator.ui.MCreator;
import net.mcreator.ui.component.util.ThreadUtil;
import net.mcreator.ui.dialogs.workspace.WorkspaceGeneratorSetupDialog;
import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.workspace.VCSInfo;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import net.mcreator.workspace.settings.WorkspaceSettingsChange;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.errors.EmptyCommitException;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.merge.MergeStrategy;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public class HistoryWorkspaceRestore {

	public static WorkspaceSettings checkout(Git git, ObjectId commit, Workspace workspace, VCSInfo info,
			ProgressMonitor monitor) throws IOException, GitAPIException {
		// keep autosave out until the checked-out model or the recovery model is loaded
		synchronized (workspace.getFileManager()) {
			if (!VCSHistory.isInCurrentHistory(git, commit))
				throw new IOException("Selected commit is no longer in the current branch history");
			validate(git, commit, workspace);
			monitor.start(3);
			monitor.beginTask(L10N.t("workspace.vcs.jump_to_selected_commit.stashing"), ProgressMonitor.UNKNOWN);
			CheckedWorkspaceIO.save(workspace);
			Workspace previousData = WorkspaceFileManager.gson.fromJson(
					WorkspaceFileManager.gson.toJson(workspace, Workspace.class), Workspace.class);
			WorkspaceSettings previousSettings = previousData.getWorkspaceSettings();
			File previousFile = workspace.getFileManager().getWorkspaceFile();
			String previousGenerator = workspace.getGenerator().getGeneratorName();
			String previousBranch = git.getRepository().getFullBranch();
			ObjectId previousHead = git.getRepository().resolve(Constants.HEAD);
			String temporaryBranch = "tmpHistoryBranch" + UUID.randomUUID();
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				boolean temporaryCreated = false;
				try {
					VCSHistory.stashBeforeCheckout(git, info);
					monitor.endTask();
					monitor.beginTask(L10N.t("workspace.vcs.jump_to_selected_commit.jumping"), 6);
					git.checkout().setName(commit.name()).call();
					monitor.update(1);
					git.branchCreate().setName(temporaryBranch).call();
					temporaryCreated = true;
					git.checkout().setName(temporaryBranch).call();
					monitor.update(1);
					VCSCommits.merge(git, git.merge().setStrategy(MergeStrategy.OURS).include(previousHead)
							.setFastForward(MergeCommand.FastForwardMode.NO_FF)
							.setMessage("Jump back to commit " + commit.name()), info);
					monitor.update(1);
					git.checkout().setName(previousBranch).call();
					monitor.update(1);
					VCSCommits.merge(git, git.merge().include(git.getRepository().resolve(temporaryBranch)), info);
					monitor.update(1);
					git.branchDelete().setBranchNames(temporaryBranch).call();
					temporaryCreated = false;
					monitor.update(1);
					monitor.endTask();
					monitor.beginTask(L10N.t("workspace.vcs.jump_to_selected_commit.cleaning"), ProgressMonitor.UNKNOWN);
					// we might need another commit to commit the merge changes
					try {
						git.add().addFilepattern(".").call();
						VCSCommits.commit(git, info).setAll(true).setAllowEmpty(false)
								.setMessage("Jump cleanup commit").call();
					} catch (EmptyCommitException ignored) {
					}
					CheckedWorkspaceIO.reload(workspace);
					monitor.endTask();
					backup.complete();
				} catch (IOException | GitAPIException | RuntimeException ex) {
					try {
						RefUpdate update = git.getRepository().updateRef(Constants.HEAD, true);
						RefUpdate.Result result;
						if (previousBranch.startsWith(Constants.R_HEADS)) {
							result = update.link(previousBranch);
						} else {
							update.setNewObjectId(previousHead);
							result = update.forceUpdate();
						}
						if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FORCED
								&& result != RefUpdate.Result.NO_CHANGE && result != RefUpdate.Result.FAST_FORWARD)
							throw new IOException("Failed to restore history HEAD: " + result);
						backup.restore(workspace, previousData, previousFile, previousGenerator);
						if (temporaryCreated)
							git.branchDelete().setBranchNames(temporaryBranch).setForce(true).call();
						backup.complete();
					} catch (IOException | GitAPIException | RuntimeException recoveryFailure) {
						ex.addSuppressed(new IOException(L10N.t("dialog.vcs.merge_abort_restore_failed",
								backup.directory().toString()), recoveryFailure));
					}
					throw ex;
				}
			}
			return previousSettings;
		}
	}

	public static void validate(Git git, ObjectId commit, Workspace workspace) throws IOException {
		Map<String, ObjectId> files = new LinkedHashMap<>();
		try (TreeWalk walk = new TreeWalk(git.getRepository())) {
			walk.addTree(git.getRepository().resolve(commit.name() + "^{tree}"));
			while (walk.next())
				if (walk.getPathString().endsWith(".mcreator")
						&& walk.getFileMode(0).getObjectType() == Constants.OBJ_BLOB
						&& !FileMode.SYMLINK.equals(walk.getFileMode(0)))
					files.put(walk.getPathString(), walk.getObjectId(0));
		}
		ObjectId file = files.get(workspace.getFileManager().getWorkspaceFile().getName());
		if (file == null && files.size() == 1)
			file = files.values().iterator().next();
		if (file == null)
			throw new IOException("Missing or ambiguous historical workspace file");
		try {
			Workspace data = WorkspaceFileManager.gson.fromJson(new String(git.getRepository().open(file).getBytes(),
					StandardCharsets.UTF_8), Workspace.class);
			requireGenerator(data == null ? null : data.getWorkspaceSettings());
		} catch (RuntimeException ex) {
			throw new IOException("Invalid historical workspace data", ex);
		}
	}

	public static void reconcile(MCreator mcreator, WorkspaceSettings previousSettings) throws IOException {
		reconcile(mcreator.getWorkspace(), previousSettings, mcreator::workspaceGeneratorSwitched,
				() -> WorkspaceGeneratorSetupDialog.runSetup(mcreator, false));
	}

	static void reconcile(Workspace workspace, WorkspaceSettings previousSettings, Runnable generatorSwitched,
			Runnable setup) throws IOException {
		CheckedWorkspaceIO.reload(workspace);
		WorkspaceSettings settings = workspace.getWorkspaceSettings();
		requireGenerator(settings);
		String generator = settings.getCurrentGenerator();
		WorkspaceSettingsChange change = new WorkspaceSettingsChange(settings, previousSettings);
		if (!generator.equals(workspace.getGenerator().getGeneratorName()) || change.modidchanged
				|| change.packagechanged || change.gradleCachesRebuildNeeded()) {
			// the complete tree has been restored by Git; migration cleanup would move or delete restored files
			Files.deleteIfExists(workspace.getFolderManager().getWorkspaceCacheDir().toPath().resolve("setupInfo"));
			workspace.switchGenerator(generator);
			ThreadUtil.runOnSwingThreadAndWait(generatorSwitched);
		}
		if (WorkspaceGeneratorSetup.shouldSetupBeRan(workspace.getGenerator())) {
			ThreadUtil.runOnSwingThreadAndWait(setup);
			if (workspace.isClosing() || WorkspaceGeneratorSetup.shouldSetupBeRan(workspace.getGenerator()))
				throw new IOException(L10N.t("dialog.vcs.history_restore.setup_failed", generator));
		}
		if (workspace.isClosing() || !generator.equals(workspace.getGenerator().getGeneratorName()))
			throw new IOException(L10N.t("dialog.vcs.history_restore.setup_failed", generator));
	}

	private static void requireGenerator(WorkspaceSettings settings) throws IOException {
		String generator = settings == null ? null : settings.getCurrentGenerator();
		if (generator == null || Generator.GENERATOR_CACHE.get(generator) == null)
			throw new IOException(L10N.t("dialog.vcs.history_restore.missing_generator", generator));
	}
}
