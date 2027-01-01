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
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import net.mcreator.workspace.settings.WorkspaceSettingsChange;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

public class HistoryWorkspaceRestore {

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
			// Git has restored the complete tree; migration cleanup would move or delete restored files.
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
