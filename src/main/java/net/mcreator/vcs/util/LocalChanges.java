/*
 * MCreator VCS plugin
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

package net.mcreator.vcs.util;

import com.google.gson.*;
import net.mcreator.workspace.Workspace;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class LocalChanges {

	public enum Kind { ELEMENT, SOUND, TRANSLATIONS, WORKSPACE, CUSTOM }
	public enum Change { ADDED, MODIFIED, DELETED, CONFLICTING }

	public record Group(String id, Kind kind, String name, Change change, Set<String> paths) {
		public Group {
			paths = Collections.unmodifiableSet(new TreeSet<>(paths));
		}
	}

	private final ObjectId head;
	private final String workspacePath;
	private final byte[] workspaceBytes;
	private final JsonObject base;
	private final JsonObject current;
	private final List<Group> groups;
	private final Set<String> generatedPaths;

	private LocalChanges(Git git, Status status, String workspacePath, String elementsRoot, String soundsRoot,
			Set<String> generatedPaths, String languageRoot) throws IOException {
		head = git.getRepository().resolve(Constants.HEAD);
		this.workspacePath = workspacePath;
		this.generatedPaths = new TreeSet<>(generatedPaths);
		Path file = git.getRepository().getWorkTree().toPath().resolve(workspacePath);
		workspaceBytes = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
		byte[] previous = readHead(git, workspacePath);
		base = json(previous);
		current = json(workspaceBytes);
		Map<String, Set<String>> owners = new HashMap<>();
		Map<String, Group> result = new TreeMap<>();
		for (String field : List.of("mod_elements", "sound_elements")) {
			Map<String, JsonObject> before = named(base, field), after = named(current, field);
			Set<String> names = new TreeSet<>(before.keySet());
			names.addAll(after.keySet());
			for (String name : names) {
				boolean element = field.equals("mod_elements");
				String id = (element ? "element:" : "sound:") + name;
				for (JsonObject data : Arrays.asList(before.get(name), after.get(name))) {
					if (data == null)
						continue;
					if (element) {
						own(owners, elementsRoot + "/" + name + ".mod.json", id);
						if (data.get("metadata") instanceof JsonObject metadata
								&& metadata.get("files") instanceof JsonArray paths)
							for (JsonElement path : paths)
								own(owners, path.getAsString(), id);
					} else if (soundsRoot != null && data.get("files") instanceof JsonArray paths) {
						for (JsonElement path : paths)
							own(owners, soundsRoot + "/" + path.getAsString() + ".ogg", id);
					} else if (!element && soundsRoot != null && data.has("file")) {
						own(owners, soundsRoot + "/" + data.get("file").getAsString() + ".ogg", id);
					}
				}
				if (!Objects.equals(before.get(name), after.get(name)))
					result.put(id, new Group(id, element ? Kind.ELEMENT : Kind.SOUND, name,
							before.get(name) == null ? Change.ADDED : after.get(name) == null ? Change.DELETED
									: Change.MODIFIED, Set.of()));
			}
		}
		if (!Objects.equals(base.get("language_map"), current.get("language_map")))
			result.put("translations", new Group("translations", Kind.TRANSLATIONS, "", Change.MODIFIED, Set.of()));
		JsonObject oldSettings = remaining(base), newSettings = remaining(current);
		if (!oldSettings.equals(newSettings) || (previous == null) != (workspaceBytes == null))
			result.put("workspace", new Group("workspace", Kind.WORKSPACE, "", Change.MODIFIED, Set.of()));
		Set<String> paths = new TreeSet<>(status.getUncommittedChanges());
		paths.addAll(status.getUntracked());
		for (String path : paths) {
			if (path.equals(workspacePath))
				continue;
			if (this.generatedPaths.contains(path) || languageRoot != null && path.startsWith(languageRoot + "/")) {
				this.generatedPaths.add(path);
				continue;
			}
			Set<String> ids = owners.get(path);
			if (ids == null && path.startsWith(elementsRoot + "/") && path.endsWith(".mod.json"))
				ids = Set.of("element:" + path.substring(elementsRoot.length() + 1, path.length() - 9));
			if (ids == null)
				ids = Set.of("custom");
			for (String id : ids) {
				Group old = result.get(id);
				Change change = status.getConflicting().contains(path) ? Change.CONFLICTING
						: status.getAdded().contains(path) || status.getUntracked().contains(path) ? Change.ADDED
						: status.getRemoved().contains(path) || status.getMissing().contains(path) ? Change.DELETED
						: Change.MODIFIED;
				Set<String> files = new TreeSet<>(old == null ? Set.of() : old.paths());
				files.add(path);
				Kind kind = id.startsWith("element:") ? Kind.ELEMENT : id.startsWith("sound:") ? Kind.SOUND : Kind.CUSTOM;
				if (old != null && change != Change.CONFLICTING)
					change = old.change() == Change.CONFLICTING ? Change.CONFLICTING
							: old.change() == change ? change : Change.MODIFIED;
				result.put(id, new Group(id, kind, id.contains(":") ? id.substring(id.indexOf(':') + 1) : "", change, files));
			}
		}
		if (status.getConflicting().contains(workspacePath))
			result.put("workspace", new Group("workspace", Kind.WORKSPACE, "", Change.CONFLICTING, Set.of(workspacePath)));
		if (result.isEmpty() && paths.contains(workspacePath))
			result.put("workspace", new Group("workspace", Kind.WORKSPACE, "", Change.MODIFIED, Set.of()));
		if (result.isEmpty() && !this.generatedPaths.isEmpty())
			result.put("generated", new Group("generated", Kind.WORKSPACE, "", Change.MODIFIED, this.generatedPaths));
		groups = result.values().stream().sorted(Comparator.comparing(Group::kind).thenComparing(Group::name)).toList();
	}

	public static LocalChanges read(Git git, Workspace workspace, Status status) throws IOException {
		Set<String> generated = new TreeSet<>();
		workspace.getGenerator().getModBaseGeneratorTemplatesList().forEach(template -> {
			if (template.toGeneratorFile("").getUsercodeComment() == null)
				generated.add(relative(workspace, template.getFile()));
		});
		return new LocalChanges(git, status, relative(workspace, workspace.getFileManager().getWorkspaceFile()),
				relative(workspace, workspace.getFolderManager().getModElementsDir()),
				workspace.getFolderManager().getSoundsDir() == null ? null
						: relative(workspace, workspace.getFolderManager().getSoundsDir()), generated,
				relative(workspace, workspace.getGenerator().getLangFilesRoot()));
	}

	static LocalChanges read(Git git, Status status, String workspacePath, Set<String> generated) throws IOException {
		return new LocalChanges(git, status, workspacePath, "elements", "sounds", generated, "lang");
	}

	public List<Group> groups() { return groups; }
	public Set<String> generatedPaths() { return Set.copyOf(generatedPaths); }
	public String workspacePath() { return workspacePath; }

	public Set<String> linkedGroups(String id) {
		Set<String> linked = new HashSet<>(Set.of(id));
		Set<String> paths = new HashSet<>();
		boolean changed;
		do {
			changed = false;
			for (Group group : groups)
				if (linked.contains(group.id()))
					paths.addAll(group.paths());
			for (Group group : groups)
				if (!Collections.disjoint(paths, group.paths()))
					changed |= linked.add(group.id());
		} while (changed);
		return Set.copyOf(linked);
	}

	public Set<String> selectedPaths(Set<String> selected) {
		Set<String> paths = new TreeSet<>();
		groups.stream().filter(group -> selected.contains(group.id())).forEach(group -> paths.addAll(group.paths()));
		if (selected.containsAll(groups.stream().map(Group::id).toList()))
			paths.addAll(generatedPaths);
		return paths;
	}

	public byte[] selectedWorkspace(Set<String> selected) throws IOException {
		if (selected.containsAll(groups.stream().map(Group::id).toList()))
			return workspaceBytes;
		JsonObject result = selected.contains("workspace") ? remaining(current) : remaining(base);
		for (String field : List.of("mod_elements", "sound_elements")) {
			Map<String, JsonObject> before = named(base, field), after = named(current, field);
			Set<String> names = new LinkedHashSet<>(before.keySet());
			names.addAll(after.keySet());
			JsonArray values = new JsonArray();
			for (String name : names) {
				JsonObject value = (selected.contains((field.equals("mod_elements") ? "element:" : "sound:") + name)
						? after : before).get(name);
				if (value != null)
					values.add(value.deepCopy());
			}
			if (base.has(field) || current.has(field))
				result.add(field, values);
		}
		JsonElement languages = (selected.contains("translations") ? current : base).get("language_map");
		if (languages != null)
			result.add("language_map", languages.deepCopy());
		return result.toString().getBytes(StandardCharsets.UTF_8);
	}

	void validate(Git git, Set<String> selected) throws IOException {
		if (selected.isEmpty() || !groups.stream().map(Group::id).toList().containsAll(selected))
			throw new IOException("Invalid or empty change selection");
		Set<String> selectedPaths = selectedPaths(selected);
		for (Group group : groups)
			if (!selected.contains(group.id()) && !Collections.disjoint(selectedPaths, group.paths()))
				throw new IOException("Select together groups that share changed files");
		Path file = git.getRepository().getWorkTree().toPath().resolve(workspacePath);
		byte[] bytes = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
		if (!Objects.equals(head, git.getRepository().resolve(Constants.HEAD)) || !Arrays.equals(workspaceBytes, bytes))
			throw new IOException("Local changes have changed; reopen the commit dialog");
		if ((head == null || readHead(git, workspacePath) == null || workspaceBytes == null) && selected.size() != groups.size())
			throw new IOException("The initial workspace commit must include all changes");
		if (selected.size() != groups.size() && base.get("workspaceSettings") instanceof JsonObject before
				&& current.get("workspaceSettings") instanceof JsonObject after) {
			for (String field : List.of("currentGenerator", "modid", "modElementsPackage"))
				if (!Objects.equals(before.get(field), after.get(field)))
					throw new IOException("Commit all changes when changing the workspace generator, mod ID or Java package");
		}
	}

	static byte[] readHead(Git git, String path) throws IOException {
		ObjectId tree = git.getRepository().resolve("HEAD^{tree}");
		if (tree == null)
			return null;
		try (TreeWalk walk = TreeWalk.forPath(git.getRepository(), path, tree)) {
			return walk == null ? null : git.getRepository().open(walk.getObjectId(0)).getBytes();
		}
	}

	private static JsonObject json(byte[] bytes) throws IOException {
		try {
			return bytes == null ? new JsonObject() : JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (RuntimeException ex) {
			throw new IOException("Invalid workspace JSON", ex);
		}
	}

	private static Map<String, JsonObject> named(JsonObject data, String field) throws IOException {
		Map<String, JsonObject> result = new LinkedHashMap<>();
		if (data.has(field) && !(data.get(field) instanceof JsonArray))
			throw new IOException("Invalid workspace entries: " + field);
		if (data.get(field) instanceof JsonArray values) {
			for (JsonElement value : values) {
				if (!(value instanceof JsonObject object) || !object.has("name")
						|| result.put(object.get("name").getAsString(), object) != null)
					throw new IOException("Invalid workspace entries: " + field);
			}
		}
		return result;
	}

	private static JsonObject remaining(JsonObject data) {
		JsonObject result = data.deepCopy();
		for (String field : List.of("mod_elements", "sound_elements", "language_map"))
			result.remove(field);
		return result;
	}

	private static void own(Map<String, Set<String>> owners, String path, String id) {
		Path normalized = Path.of(path.replace('\\', '/')).normalize();
		if (!normalized.isAbsolute() && !normalized.startsWith(".."))
			owners.computeIfAbsent(normalized.toString().replace('\\', '/'), key -> new TreeSet<>()).add(id);
	}

	private static String relative(Workspace workspace, File file) {
		return workspace.getWorkspaceFolder().toPath().toAbsolutePath().normalize()
				.relativize(file.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/');
	}
}
