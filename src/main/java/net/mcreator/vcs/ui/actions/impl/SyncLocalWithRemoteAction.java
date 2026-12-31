/*
 * MCreator VCS plugin
 * Copyright (C) 2020 Pylo and contributors
 * Copyright (C) 2023, Defeatomizer
 * Copyright (C) 2026, bo bo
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

package net.mcreator.vcs.ui.actions.impl;

import net.mcreator.generator.Generator;
import net.mcreator.generator.setup.WorkspaceGeneratorSetup;
import net.mcreator.ui.action.ActionRegistry;
import net.mcreator.ui.action.impl.workspace.WorkspaceSettingsAction;
import net.mcreator.ui.dialogs.workspace.WorkspaceGeneratorSetupDialog;
import net.mcreator.ui.init.L10N;
import net.mcreator.ui.init.UIRES;
import net.mcreator.vcs.ui.dialogs.VCSCommitDialog;
import net.mcreator.vcs.util.*;
import net.mcreator.vcs.workspace.WorkspaceVCS;
import net.mcreator.workspace.TerribleWorkspaceHacks;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import net.mcreator.workspace.settings.WorkspaceSettingsChange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PushCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.EmptyCommitException;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.transport.CredentialsProvider;

import javax.swing.*;
import java.awt.*;
import java.io.File;
import java.io.IOException;

public class SyncLocalWithRemoteAction extends VCSAction {

	private static final Logger LOG = LogManager.getLogger("VCS to remote");

	public SyncLocalWithRemoteAction(ActionRegistry actionRegistry) {
		super(actionRegistry, L10N.t("action.vcs.sync_with_remote_workspace"), e -> {
			actionRegistry.getMCreator().setCursor(new Cursor(Cursor.WAIT_CURSOR));

			boolean needsWorkspaceBuildAfter = false;

			// save workspace to FS first here, so the changes get detected by git
			if (!CheckedWorkspaceIO.save(actionRegistry.getMCreator())) {
				actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
				return;
			}
			WorkspaceVCS workspaceVCS = WorkspaceVCS.getVCSWorkspace(actionRegistry.getMCreator().getWorkspace());
			Git git = workspaceVCS.getGit();

			CredentialsProvider credentialsProvider = workspaceVCS.getCredentialsProvider(
					actionRegistry.getMCreator().getWorkspaceFolder(), actionRegistry.getMCreator());
			DialogProgressMonitor monitor = new DialogProgressMonitor(actionRegistry.getMCreator(),
					L10N.t("action.vcs.sync_with_remote_workspace.title"));

			ICustomSyncHandler mergeHandler = new MCreatorWorkspaceSyncHandler(actionRegistry.getMCreator());

			RevCommit excluded = null;
			LocalChanges changes = null;
			WorkspaceSyncBackup backup = null;
			boolean aborted = false;
			Workspace originalWorkspace = actionRegistry.getMCreator().getWorkspace();
			Workspace originalData = WorkspaceFileManager.gson.fromJson(
					WorkspaceFileManager.gson.toJson(originalWorkspace, Workspace.class), Workspace.class);
			File originalFile = originalWorkspace.getFileManager().getWorkspaceFile();
			String originalGenerator = originalWorkspace.getGenerator().getGeneratorName();
			try {
				// if we have changes, ask user to commit them before syncing
				try {
					backup = DialogProgressMonitor.runTask(monitor, "SyncLocalWithRemote-Backup",
							() -> new WorkspaceSyncBackup(git));
					// generate base at this point too
					actionRegistry.getMCreator().getGenerator().generateBase();
					Status status = git.status().call();
					if (!status.isClean()) {
						changes = LocalChanges.read(git, actionRegistry.getMCreator().getWorkspace(), status);
						VCSCommitDialog.Selection selection = VCSCommitDialog.getVCSCommitDialog(actionRegistry.getMCreator(),
								actionRegistry.getMCreator().getWorkspace(), changes);
						if (selection == null) {
							actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
							return;
						}
						// first commit our changes
						VCSCommits.commitSelected(git, workspaceVCS.getInfo(), changes, selection.groups(), selection.message());
					}
					excluded = VCSCommits.shelveLocalChanges(git, workspaceVCS.getInfo());
					if (excluded != null) {
						CheckedWorkspaceIO.reload(actionRegistry.getMCreator().getWorkspace());
						if (!actionRegistry.getMCreator().getGenerator().generateBase())
							throw new IOException("Failed to generate the selected workspace");
						try {
							git.add().addFilepattern(".").call();
							VCSCommits.commit(git, workspaceVCS.getInfo()).setAllowEmpty(false)
									.setMessage("MCreator selected workspace files").call();
						} catch (EmptyCommitException ignored) {
						}
					}
					Workspace localWorkspace = actionRegistry.getMCreator().getWorkspace();
					WorkspaceSettings preMergeSettings = GSONClone.deepClone(localWorkspace.getWorkspaceSettings(),
							WorkspaceSettings.class);
					// if custom merge handler was required
					VCSCommits.RemoteSyncResult syncResult = DialogProgressMonitor.runTask(monitor,
							"SyncLocalWithRemote-ResolveConflict",
							() -> VCSCommits.fetchAndMerge(git, workspaceVCS.getInfo(), credentialsProvider, monitor, mergeHandler));
					if (syncResult != null) {
						needsWorkspaceBuildAfter = syncResult.requiredCustomMergeHandler();
						// possible refactor after sync start
						TerribleWorkspaceHacks.reloadFromFS(actionRegistry.getMCreator().getWorkspace());
						if (!localWorkspace.getWorkspaceSettings().getCurrentGenerator()
								.equals(localWorkspace.getGenerator().getGeneratorName())) {
							LOG.debug("Switching local workspace generator to "
									+ localWorkspace.getWorkspaceSettings().getCurrentGenerator());

							WorkspaceGeneratorSetup.cleanupGeneratorForSwitchTo(localWorkspace,
									Generator.GENERATOR_CACHE.get(
											localWorkspace.getWorkspaceSettings().getCurrentGenerator()));
							localWorkspace.switchGenerator(
									localWorkspace.getWorkspaceSettings().getCurrentGenerator());
							WorkspaceGeneratorSetupDialog.runSetup(actionRegistry.getMCreator(), false);
						}
						WorkspaceSettingsChange workspaceSettingsChange = new WorkspaceSettingsChange(
								preMergeSettings, localWorkspace.getWorkspaceSettings());
						if (workspaceSettingsChange.refactorNeeded())
							WorkspaceSettingsAction.refactorWorkspace(actionRegistry.getMCreator(),
									workspaceSettingsChange);
						// possible refactor after sync end

						// we might need to make another commit to commit the merge changes
						try {
							git.rm().addFilepattern(".").call();
							git.add().addFilepattern(".").call();
							VCSCommits.commit(git, workspaceVCS.getInfo()).setAll(true).setAllowEmpty(false)
									.setMessage("MCreator " + syncResult.mergeMessage()).call();
						} catch (EmptyCommitException ignored) {
						}

					}
				} catch (SyncAbortedException ex) {
					aborted = true;
					try {
						WorkspaceSyncBackup recovery = backup;
						DialogProgressMonitor.runTask(monitor, "SyncLocalWithRemote-Restore", () -> {
							recovery.restore(originalWorkspace, originalData, originalFile, originalGenerator);
							return null;
						});
						VCSCommits.dropStash(git, excluded);
						actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
								L10N.t("statusbar.vcs.sync_aborted"));
					} catch (Exception restoreFailure) {
						LOG.error("Failed to restore the workspace after aborting synchronization", restoreFailure);
						JOptionPane.showMessageDialog(actionRegistry.getMCreator(), restoreFailure.getMessage(),
								L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.title"), JOptionPane.ERROR_MESSAGE);
					}
					return;
				} catch (Exception ex) {
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
							L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.message", ex.getMessage()),
							L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.title"), JOptionPane.ERROR_MESSAGE);
					LOG.error("Failed to pull from remote!", ex);
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
					return;
				}

				// push local changes to remote in all cases
				try {
					boolean pushed = DialogProgressMonitor.runTask(monitor, "SyncLocalWithRemote", () -> {
						PushCommand pushCommand = git.push();
						pushCommand.setCredentialsProvider(credentialsProvider);
						pushCommand.setProgressMonitor(monitor);
						pushCommand.setRemote("origin").add(git.getRepository().getBranch());
						return VCSCommits.checkPushResults(pushCommand.call());
					});

					BranchTrackingStatus trackingStatus = BranchTrackingStatus.of(git.getRepository(),
							git.getRepository().getBranch());
					if (!pushed) {
						actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
								L10N.t("statusbar.vcs.push.up_to_date"));
						actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
						JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
								L10N.t("statusbar.vcs.push.up_to_date"),
								L10N.t("action.vcs.sync_with_remote_workspace.title"), JOptionPane.INFORMATION_MESSAGE);
					} else if (trackingStatus != null) {
						actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
								L10N.t("statusbar.vcs.sync_with_remote_workspace.diff_message",
										trackingStatus.getAheadCount(), trackingStatus.getBehindCount()));
					}
				} catch (Exception ex) {
					LOG.error("Failed to push to remote!", ex);
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
							L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.message", ex.getMessage()),
							L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.title"), JOptionPane.ERROR_MESSAGE);
				}

			} finally {
				try {
					if (!aborted && changes != null)
						VCSCommits.restoreLocalChanges(git, excluded, changes.workspacePath(), changes.generatedPaths());
					if (!aborted && excluded != null)
						CheckedWorkspaceIO.reload(actionRegistry.getMCreator().getWorkspace());
					if (backup != null)
						backup.close();
				} catch (IOException ex) {
					LOG.error("Failed to restore excluded local changes", ex);
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(), ex.getMessage(),
							L10N.t("dialog.vcs.sync_with_remote_workspace.general_fail.title"), JOptionPane.ERROR_MESSAGE);
					needsWorkspaceBuildAfter = false;
				} finally {
					actionRegistry.getMCreator().getWorkspacePanel().reloadWorkspaceTab();
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
				}
			}

			if (needsWorkspaceBuildAfter)
				actionRegistry.buildWorkspace.doAction();
		});
		setIcon(UIRES.get("16px.vcs_push"));
	}

}
