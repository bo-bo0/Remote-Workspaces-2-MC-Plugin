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

package net.mcreator.vcs.ui.component;

import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.util.LocalChanges;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.elements.ModElement;

import javax.swing.*;
import java.awt.*;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public class LocalChangesPanel extends JPanel {

	private final Map<String, JCheckBox> selections = new LinkedHashMap<>();

	public LocalChangesPanel(Workspace workspace, LocalChanges changes, boolean selectable) {
		super(new BorderLayout(0, 5));
		JPanel changelist = new JPanel();
		changelist.setLayout(new BoxLayout(changelist, BoxLayout.PAGE_AXIS));
		for (LocalChanges.Group group : changes.groups()) {
			String name = switch (group.kind()) {
				case ELEMENT -> group.name().replaceAll("([a-z0-9])([A-Z])", "$1 $2");
				case SOUND -> L10N.t("dialog.vcs.changes.sound", group.name());
				case TRANSLATIONS -> L10N.t("dialog.vcs.changes.translations");
				case WORKSPACE -> L10N.t("dialog.vcs.changes.workspace");
				case CUSTOM -> L10N.t("dialog.vcs.changes.custom");
			};
			String text = L10N.t("dialog.vcs.changes.entry", name,
					L10N.t("dialog.vcs.changes." + group.change().name().toLowerCase(java.util.Locale.ROOT)));
			Icon icon = UIManager.getIcon(group.kind() == LocalChanges.Kind.CUSTOM ? "FileView.fileIcon" : "FileView.directoryIcon");
			if (group.kind() == LocalChanges.Kind.ELEMENT && workspace != null) {
				ModElement element = workspace.getModElementByName(group.name());
				if (element != null) {
					ImageIcon image = element.getElementIcon();
					if (image == null && element.getType() != null)
						image = element.getType().getIcon();
					if (image != null)
						icon = new ImageIcon(image.getImage().getScaledInstance(24, 24, Image.SCALE_SMOOTH));
				}
			}
			JPanel row = new JPanel(new BorderLayout(5, 0));
			JLabel label = new JLabel(text, icon, SwingConstants.LEFT);
			label.setToolTipText(group.paths().isEmpty() ? changes.workspacePath() : String.join(", ", group.paths()));
			row.add("Center", label);
			if (selectable) {
				JCheckBox checkbox = new JCheckBox();
				checkbox.setSelected(true);
				checkbox.getAccessibleContext().setAccessibleName(text);
				selections.put(group.id(), checkbox);
				row.add("West", checkbox);
			}
			row.setAlignmentX(LEFT_ALIGNMENT);
			row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 32));
			changelist.add(row);
		}
		JScrollPane scroll = new JScrollPane(changelist);
		scroll.setPreferredSize(new Dimension(550, 230));
		add("North", L10N.label("dialog.vcs.changes.title"));
		add("Center", scroll);
		if (selectable) {
			JPanel controls = new JPanel(new BorderLayout());
			JCheckBox all = L10N.checkbox("dialog.vcs.changes.select_all");
			all.setSelected(true);
			all.addActionListener(event -> selections.values().forEach(box -> box.setSelected(all.isSelected())));
			selections.forEach((id, box) -> box.addActionListener(event -> {
				changes.linkedGroups(id).forEach(linked -> selections.get(linked).setSelected(box.isSelected()));
				all.setSelected(selections.values().stream().allMatch(AbstractButton::isSelected));
			}));
			controls.add("North", all);
			controls.add("South", new JLabel("<html><body style='width: 500px'>"
					+ L10N.t("dialog.vcs.changes.selection_help") + "</body></html>"));
			add("South", controls);
		}
	}

	public Set<String> getSelectedGroups() {
		return selections.entrySet().stream().filter(entry -> entry.getValue().isSelected()).map(Map.Entry::getKey)
				.collect(Collectors.toUnmodifiableSet());
	}
}
