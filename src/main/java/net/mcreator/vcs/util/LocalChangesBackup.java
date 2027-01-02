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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.util.diff.ResultSide;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

class LocalChangesBackup {

	static void restore(Git git, RevCommit stash, String workspacePath, Set<String> generated) throws IOException {
		restore(git, stash, workspacePath, generated, true);
	}

	static void restore(Git git, RevCommit stash, String workspacePath, Set<String> generated, boolean dropStash)
			throws IOException {
		if (stash == null)
			return;
		try (RevWalk walk = new RevWalk(git.getRepository()); var inserter = git.getRepository().newObjectInserter()) {
			RevCommit saved = walk.parseCommit(stash);
			RevCommit base = walk.parseCommit(saved.getParent(0));
			RevCommit index = walk.parseCommit(saved.getParent(1));
			Map<String, DirCacheEntry> before = tree(git, base.getTree()), working = tree(git, saved.getTree());
			Map<String, byte[]> restore = new LinkedHashMap<>();
			Set<String> filtered = new HashSet<>(generated);
			filtered.add(workspacePath);
			for (String path : filtered) {
				byte[] old = bytes(git, before.get(path)), local = bytes(git, working.get(path));
				if (!Arrays.equals(old, local)) {
					if (path.equals(workspacePath)) {
						byte[] remote = LocalChanges.readHead(git, path);
						if (!Arrays.equals(old, remote) && !Arrays.equals(local, remote)) {
							JsonObject b = json(old), l = json(local), r = json(remote);
							if (!WorkspaceDataMerge.conflictingFields(b, l, r).isEmpty())
								throw new IOException("Excluded workspace data conflicts with incoming changes");
							local = WorkspaceDataMerge.merge(b, l, r, b).toString().getBytes(StandardCharsets.UTF_8);
						}
					}
					restore.put(path, local);
				}
			}
			ObjectId filteredIndex = filteredCommit(git, inserter, index, before, filtered, List.of(base));
			List<ObjectId> parents = new ArrayList<>(List.of(base, filteredIndex));
			if (saved.getParentCount() > 2)
				parents.add(saved.getParent(2));
			ObjectId filteredStash = filteredCommit(git, inserter, saved, before, filtered, parents);
			inserter.flush();
			git.stashApply().setStashRef(filteredStash.name()).setRestoreIndex(true).call();
			Path root = git.getRepository().getWorkTree().getCanonicalFile().toPath();
			for (var entry : restore.entrySet()) {
				Path destination = root.resolve(entry.getKey());
				Path canonical = destination.toFile().getCanonicalFile().toPath();
				if (!canonical.startsWith(root) || canonical.equals(root) || Files.isDirectory(destination))
					throw new IOException("Unsafe restoration path: " + entry.getKey());
				if (entry.getValue() == null) {
					Files.deleteIfExists(destination);
				} else {
					FileSyncHandle handle = new FileSyncHandle(entry.getKey());
					handle.setLocalBytes(entry.getValue());
					handle.writeTo(destination, ResultSide.LOCAL);
				}
			}
			if (dropStash)
				VCSCommits.dropStash(git, stash);
		} catch (Exception ex) {
			throw new IOException(L10N.t("dialog.vcs.changes.restore_failed", stash.getName()), ex);
		}
	}

	private static ObjectId filteredCommit(Git git, ObjectInserter inserter, RevCommit commit,
			Map<String, DirCacheEntry> base, Set<String> filtered, List<? extends ObjectId> parents) throws IOException {
		Map<String, DirCacheEntry> entries = tree(git, commit.getTree());
		for (String path : filtered) {
			if (base.containsKey(path))
				entries.put(path, base.get(path));
			else
				entries.remove(path);
		}
		DirCache cache = DirCache.newInCore();
		var builder = cache.builder();
		entries.values().stream().sorted((left, right) -> org.eclipse.jgit.util.Paths.compare(
				left.getRawPath(), 0, left.getRawPath().length, left.getRawMode(),
				right.getRawPath(), 0, right.getRawPath().length, right.getRawMode())).forEach(builder::add);
		builder.finish();
		CommitBuilder result = new CommitBuilder();
		result.setTreeId(cache.writeTree(inserter));
		result.setParentIds(parents);
		result.setAuthor(commit.getAuthorIdent());
		result.setCommitter(commit.getCommitterIdent());
		result.setMessage(commit.getFullMessage());
		return inserter.insert(result);
	}

	private static Map<String, DirCacheEntry> tree(Git git, ObjectId tree) throws IOException {
		DirCache cache = DirCache.newInCore();
		try (var reader = git.getRepository().newObjectReader()) {
			var builder = cache.builder();
			builder.addTree(new byte[0], 0, reader, tree);
			builder.finish();
		}
		Map<String, DirCacheEntry> entries = new HashMap<>();
		for (int i = 0; i < cache.getEntryCount(); i++)
			entries.put(cache.getEntry(i).getPathString(), cache.getEntry(i));
		return entries;
	}

	private static byte[] bytes(Git git, DirCacheEntry entry) throws IOException {
		return entry == null ? null : git.getRepository().open(entry.getObjectId()).getBytes();
	}

	private static JsonObject json(byte[] bytes) throws IOException {
		if (bytes == null)
			throw new IOException("Cannot merge a deleted workspace file");
		return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
	}
}
