/*
 * MCreator VCS plugin
 * Copyright (C) 2020 Pylo and contributors
 * Copyright (C) 2023, Defeatomizer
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

package net.mcreator.vcs.ui.actions.impl;

import net.mcreator.generator.Generator;
import net.mcreator.generator.setup.WorkspaceGeneratorSetup;
import net.mcreator.ui.action.ActionRegistry;
import net.mcreator.ui.action.impl.workspace.WorkspaceSettingsAction;
import net.mcreator.ui.dialogs.workspace.WorkspaceGeneratorSetupDialog;
import net.mcreator.ui.init.L10N;
import net.mcreator.ui.init.UIRES;
import net.mcreator.vcs.util.*;
import net.mcreator.vcs.workspace.WorkspaceVCS;
import net.mcreator.workspace.TerribleWorkspaceHacks;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.settings.WorkspaceSettings;
import net.mcreator.workspace.settings.WorkspaceSettingsChange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchResult;

import javax.swing.*;
import java.awt.*;

public class SyncRemoteToLocalAction extends VCSAction {

	private static final Logger LOG = LogManager.getLogger("VCS from remote");

	public SyncRemoteToLocalAction(ActionRegistry actionRegistry) {
		super(actionRegistry, L10N.t("action.vcs.pull"), e -> {
			actionRegistry.getMCreator().setCursor(new Cursor(Cursor.WAIT_CURSOR));

			// save workspace to FS first here, so the changes get detected by git
			if (!CheckedWorkspaceIO.save(actionRegistry.getMCreator())) {
				actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
				return;
			}
			// generate base at this point too
			actionRegistry.getMCreator().getGenerator().generateBase();

			WorkspaceVCS workspaceVCS = WorkspaceVCS.getVCSWorkspace(actionRegistry.getMCreator().getWorkspace());
			Git git = workspaceVCS.getGit();

			CredentialsProvider credentialsProvider = workspaceVCS.getCredentialsProvider(
					actionRegistry.getMCreator().getWorkspaceFolder(), actionRegistry.getMCreator());
			DialogProgressMonitor monitor = new DialogProgressMonitor(actionRegistry.getMCreator(),
					L10N.t("action.vcs.pull.title"));

			ICustomSyncHandler mergeHandler = new MCreatorWorkspaceSyncHandler(actionRegistry.getMCreator());

			try {
				// first we fetch remote changes
				FetchResult fetchResult = DialogProgressMonitor.runTask(monitor, "SyncRemoteToLocal-Fetch",
						() -> git.fetch().setRemote(VCSBranches.syncTarget(git).remote()).setCredentialsProvider(credentialsProvider)
								.setProgressMonitor(monitor).call());

				// check if we fetched anything
				ObjectId fetchHead = VCSCommits.remoteHead(git, fetchResult);
				if (fetchHead == null) {
					actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
							L10N.t("statusbar.vcs.pull.no_commits"));
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
					return;
				}

				if (VCSCommits.isAlreadyUpToDate(git, fetchHead)) {
					actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
							L10N.t("statusbar.vcs.pull.up_to_date"));
					actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
							L10N.t("statusbar.vcs.pull.up_to_date"), L10N.t("action.vcs.pull.title"),
							JOptionPane.INFORMATION_MESSAGE);
					return;
				}

				Workspace localWorkspace = actionRegistry.getMCreator().getWorkspace();
				WorkspaceSettings preMergeSettings = GSONClone.deepClone(localWorkspace.getWorkspaceSettings(),
						WorkspaceSettings.class);
				boolean accepted = DialogProgressMonitor.runTask(monitor, "SyncRemoteToLocal", () ->
						VCSCommits.pullRemote(git, fetchHead, workspaceVCS.getInfo(), monitor, mergeHandler));

				// we can pull from remote only if custom merge handler was not required and no user interaction was required
				if (accepted) {
					// possible refactor after sync start
					TerribleWorkspaceHacks.reloadFromFS(actionRegistry.getMCreator().getWorkspace());

					localWorkspace = actionRegistry.getMCreator().getWorkspace();
					if (!localWorkspace.getWorkspaceSettings().getCurrentGenerator()
							.equals(localWorkspace.getGenerator().getGeneratorName())) {
						LOG.debug("Switching local workspace generator to " + localWorkspace.getWorkspaceSettings()
								.getCurrentGenerator());
						WorkspaceGeneratorSetup.cleanupGeneratorForSwitchTo(localWorkspace,
								Generator.GENERATOR_CACHE.get(
										localWorkspace.getWorkspaceSettings().getCurrentGenerator()));
						localWorkspace.switchGenerator(localWorkspace.getWorkspaceSettings().getCurrentGenerator());
						WorkspaceGeneratorSetupDialog.runSetup(actionRegistry.getMCreator(), false);
					}
					WorkspaceSettingsChange workspaceSettingsChange = new WorkspaceSettingsChange(preMergeSettings,
							localWorkspace.getWorkspaceSettings());
					if (workspaceSettingsChange.refactorNeeded())
						WorkspaceSettingsAction.refactorWorkspace(actionRegistry.getMCreator(),
								workspaceSettingsChange);
					// possible refactor after sync end

					actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
							L10N.t("statusbar.vcs.pull.changes_synced"));
					actionRegistry.getMCreator().getWorkspacePanel().reloadWorkspaceTab();
				} else {
					JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
							L10N.t("dialog.vcs.error.local_changes_not_synced.message"),
							L10N.t("dialog.vcs.error.local_changes_not_synced.title"), JOptionPane.WARNING_MESSAGE);
					actionRegistry.getMCreator().getStatusBar().setPersistentMessage(
							L10N.t("statusbar.vcs.pull.local_changes_not_synced"));
				}
			} catch (Exception ex) {
				LOG.error("Sync from remote failed", ex);
				String message = ex.getMessage();
				for (Throwable suppressed : ex.getSuppressed())
					message += "\n" + suppressed.getMessage();
				JOptionPane.showMessageDialog(actionRegistry.getMCreator(),
						L10N.t("dialog.vcs.error.sync_failed.message", message),
						L10N.t("dialog.vcs.error.sync_failed.title"), JOptionPane.ERROR_MESSAGE);
			}

			actionRegistry.getMCreator().setCursor(Cursor.getDefaultCursor());
		});
		setIcon(UIRES.get("16px.vcs_pull"));
	}

}
