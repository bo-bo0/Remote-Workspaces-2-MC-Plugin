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

package net.mcreator.vcs.ui.dialogs;

import net.mcreator.ui.component.util.PanelUtils;
import net.mcreator.ui.init.L10N;
import net.mcreator.ui.laf.themes.Theme;
import net.mcreator.vcs.ui.component.LocalChangesPanel;
import net.mcreator.vcs.util.LocalChanges;
import net.mcreator.workspace.Workspace;

import javax.swing.*;
import java.awt.*;
import java.util.Set;

public class VCSCommitDialog {

	public record Selection(String message, Set<String> groups) {
		public Selection {
			groups = Set.copyOf(groups);
		}
	}

	public static Selection getVCSCommitDialog(Window parent, Workspace workspace, LocalChanges changes) {
		JPanel main = new JPanel(new BorderLayout(0, 5));

		LocalChangesPanel localChanges = new LocalChangesPanel(workspace, changes, true);
		main.add("North", localChanges);

		JLabel label = L10N.label("dialog.vcs.commit_short_message");
		JTextArea commitMessage = new JTextArea();
		commitMessage.setLineWrap(true);
		commitMessage.setWrapStyleWord(true);

		JScrollPane spane = new JScrollPane(commitMessage);
		spane.setBorder(BorderFactory.createLineBorder(Theme.current().getAltBackgroundColor()));
		spane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_ALWAYS);
		spane.setPreferredSize(new Dimension(550, 60));

		main.add("South", PanelUtils.northAndCenterElement(label, spane));

		while (true) {
			int option = JOptionPane.showOptionDialog(parent, main, L10N.t("dialog.vcs.commit_enter_message"),
					JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null,
					new String[] { L10N.t("dialog.vcs.commit_sync"), UIManager.getString("OptionPane.cancelButtonText") },
					L10N.t("dialog.vcs.commit_sync"));
			if (option != 0)
				break;
			if (!localChanges.getSelectedGroups().isEmpty() && !commitMessage.getText().isBlank())
				return new Selection(commitMessage.getText(), localChanges.getSelectedGroups());
			JOptionPane.showMessageDialog(parent, L10N.t("dialog.vcs.changes.selection_required"),
					L10N.t("dialog.vcs.commit_enter_message"), JOptionPane.WARNING_MESSAGE);
		}

		return null;
	}

}
