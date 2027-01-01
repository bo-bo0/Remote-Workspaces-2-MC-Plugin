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

package net.mcreator.vcs.ui.component;

import net.mcreator.minecraft.RegistryNameFixer;
import net.mcreator.ui.MCreator;
import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.ui.actions.impl.BranchSwitchAction;
import net.mcreator.vcs.workspace.WorkspaceVCS;
import net.mcreator.vcs.util.DialogProgressMonitor;
import net.mcreator.vcs.util.VCSBranches;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.transport.CredentialsProvider;

import javax.swing.*;
import java.awt.*;
import java.util.List;
import java.util.function.Consumer;

public class BranchesPopup extends JPopupMenu {

	private static final Logger LOG = LogManager.getLogger("Branches Popup");

	public BranchesPopup(WorkspaceVCS workspaceVCS, MCreator mcreator, Consumer<Ref> refHandler) {
		try {
			Git git = workspaceVCS.getGit();

			if (refHandler == null) {
				JMenuItem newBranch = new JMenuItem(L10N.t("dialog.vcs.branches_popup.new_branch"));
				add(newBranch);
				newBranch.addActionListener(e -> {
					String newBranchName = JOptionPane.showInputDialog(mcreator,
							L10N.t("dialog.vcs.branches_popup.new_branch.message"),
							L10N.t("dialog.vcs.branches_popup.new_branch.title"), JOptionPane.QUESTION_MESSAGE);
					if (newBranchName != null) {
						newBranchName = RegistryNameFixer.fix(newBranchName);
						if (!newBranchName.isEmpty()) {
							try {
								String remote = VCSBranches.create(git, newBranchName);

								mcreator.getWorkspacePanel().reloadWorkspaceTab();

								try { // try to push if remote exists
									if (remote != null) {
										CredentialsProvider credentials = workspaceVCS.getCredentialsProvider(mcreator.getWorkspaceFolder(), mcreator);
										pushBranch(git, newBranchName, remote, credentials, mcreator);
									}
								} catch (Exception ex) {
									LOG.error("Failed to push new branch", ex);
									JOptionPane.showMessageDialog(mcreator,
											L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.message", ex.getMessage()),
											L10N.t("dialog.vcs.sync_with_remote_workspace.push_fail.title"), JOptionPane.ERROR_MESSAGE);
								}
							} catch (Exception er) {
								LOG.error("Failed to create branch", er);
								showError(mcreator, "dialog.vcs.branches_popup.new_branch.title", er);
							}
						} else {
							JOptionPane.showMessageDialog(mcreator,
									L10N.t("dialog.vcs.branches_popup.new_branch.invalid.message"),
									L10N.t("dialog.vcs.branches_popup.new_branch.invalid.title"),
									JOptionPane.ERROR_MESSAGE);
						}
					}
				});
				addSeparator();

				JMenuItem rename = new JMenuItem(L10N.t("dialog.vcs.branches_popup.rename_branch"));
				add(rename);
				rename.addActionListener(e -> {
					String newName = JOptionPane.showInputDialog(mcreator,
							L10N.t("dialog.vcs.branches_popup.rename_branch.message"),
							L10N.t("dialog.vcs.branches_popup.rename_branch.title"), JOptionPane.QUESTION_MESSAGE);
					if (newName != null) {
						newName = RegistryNameFixer.fix(newName);
						if (!newName.isEmpty()) {
							try {
								BranchConfig tracking = new BranchConfig(git.getRepository().getConfig(), VCSBranches.currentBranch(git));
								CredentialsProvider credentials = tracking.getRemote() != null && tracking.getMerge() != null
										&& !".".equals(tracking.getRemote())
										? workspaceVCS.getCredentialsProvider(mcreator.getWorkspaceFolder(), mcreator) : null;
								DialogProgressMonitor monitor = new DialogProgressMonitor(mcreator,
										L10N.t("dialog.vcs.branches_popup.rename_branch.title"));
								String name = newName;
								DialogProgressMonitor.runTask(monitor, "BranchesPopup-RenameBranch", () -> {
									VCSBranches.rename(git, name, credentials, monitor);
									return null;
								});
							} catch (Exception er) {
								LOG.error("Failed to rename branch", er);
								showError(mcreator, "dialog.vcs.branches_popup.rename_branch.title", er);
							} finally {
								mcreator.getWorkspacePanel().reloadWorkspaceTab();
							}
						} else {
							JOptionPane.showMessageDialog(mcreator,
									L10N.t("dialog.vcs.branches_popup.rename_branch.invalid.message"),
									L10N.t("dialog.vcs.branches_popup.rename_branch.invalid.title"),
									JOptionPane.ERROR_MESSAGE);
						}
					}
				});
				addSeparator();
			}

			List<Ref> refs = git.branchList().setListMode(ListBranchCommand.ListMode.ALL).call();

			for (Ref ref : refs) {
				if (refHandler != null && git.getRepository().getFullBranch().equals(ref.getName()))
					continue;

				JMenuItem menuItem;
				if (refHandler != null) {
					menuItem = new JMenuItem(ref.getName());
					menuItem.addActionListener(e -> refHandler.accept(ref));
				} else {
					menuItem = new JRadioButtonMenuItem(ref.getName());
					if (git.getRepository().getFullBranch().equals(ref.getName())) {
						menuItem.setSelected(true);
					} else {
						menuItem.addActionListener(
								e -> BranchSwitchAction.switchBranch(mcreator, workspaceVCS, ref.getName()));
					}
				}
				add(menuItem);
			}
		} catch (Exception ex) {
			LOG.error("Failed to load branch menu", ex);
			removeAll();
			showError(mcreator, "dialog.vcs.branches_popup.fetch_branches", ex);
		}
	}

	static void pushBranch(Git git, String branchName, String remote, CredentialsProvider credentials, Window parent) throws Exception {
		DialogProgressMonitor monitor = new DialogProgressMonitor(parent,
				L10N.t("dialog.vcs.branches_popup.new_branch.title"));
		DialogProgressMonitor.runTask(monitor, "BranchesPopup-PushBranch", () -> {
			VCSBranches.push(git, branchName, new VCSBranches.RemoteBranch(remote, Constants.R_HEADS + branchName),
					credentials, monitor);
			return null;
		});
	}

	public static void showError(Component parent, String title, Exception ex) {
		String reason = ex.getMessage() != null ? ex.getMessage() : ex.toString();
		JOptionPane.showMessageDialog(parent, L10N.t("dialog.vcs.branches_popup.failed.message", reason),
				L10N.t(title), JOptionPane.ERROR_MESSAGE);
	}

}
