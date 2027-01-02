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
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectIdRef;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.merge.MergeMessageFormatter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;

import java.io.IOException;
import java.util.*;

public class VCSCommits {

	public static boolean pullRemote(Git git, ObjectId remote, VCSInfo info, ProgressMonitor monitor,
			ICustomSyncHandler handler) throws GitAPIException, IOException {
		try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
			boolean accepted;
			try {
				RevCommit stash = git.stashCreate().setPerson(info.getCommitIdentity()).setIncludeUntracked(true).call();
				ObjectId local = stash != null ? stash : git.getRepository().resolve(Constants.HEAD);
				SyncTwoRefsWithMerge.SyncResult result = SyncTwoRefsWithMerge.sync(git, local, remote, handler, null, true);
				accepted = !result.requiredCustomMergeHandler() && !result.requiredUserAction();
				if (accepted) {
					mergeRemote(git, remote, info, monitor);
					if (stash != null) {
						try {
							git.stashApply().setStashRef(stash.getName()).setRestoreIndex(true).call();
						} catch (GitAPIException ex) {
							throw new IOException(L10N.t("dialog.vcs.changes.restore_failed", stash.getName()), ex);
						}
					}
				}
			} catch (GitAPIException | IOException | RuntimeException ex) {
				try {
					backup.restore();
					backup.complete();
				} catch (IOException | RuntimeException recoveryFailure) {
					ex.addSuppressed(recoveryFailure);
				}
				throw ex;
			}
			if (!accepted)
				backup.restore();
			backup.complete();
			return accepted;
		}
	}

	public static RemoteSyncResult fetchAndMerge(Git git, VCSInfo info, CredentialsProvider credentials,
			ProgressMonitor monitor, ICustomSyncHandler handler) throws GitAPIException, IOException {
		// next we check if there are any commits on the remote
		FetchResult fetch = git.fetch().setRemote(VCSBranches.syncTarget(git).remote()).setCredentialsProvider(credentials)
				.setProgressMonitor(monitor).call();
		ObjectId remote = remoteHead(git, fetch);
		if (remote == null)
			return null;
		ObjectId head = git.getRepository().resolve(Constants.HEAD);
		String mergeMessage = new MergeMessageFormatter().format(Collections.singletonList(
				new ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, remote.getName(), remote)),
				new ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, head.getName(), head));
		SyncTwoRefsWithMerge.SyncResult result = SyncTwoRefsWithMerge.sync(git, head, remote, handler, () -> {
			// fix in case if merge was not committed yet
			if (git.getRepository().getRepositoryState() == RepositoryState.MERGING_RESOLVED) {
				git.rm().addFilepattern(".").call();
				git.add().addFilepattern(".").call();
				commit(git, info).setAll(true).setMessage(mergeMessage).call();
			}
			// we pull changes before custom merge handler tasks
			mergeRemote(git, remote, info, monitor);
		}, false);
		return new RemoteSyncResult(mergeMessage, result.requiredCustomMergeHandler());
	}

	public record RemoteSyncResult(String mergeMessage, boolean requiredCustomMergeHandler) {}

	public static boolean checkPushResults(Iterable<PushResult> results) throws IOException {
		boolean hasUpdates = false;
		boolean changed = false;
		for (PushResult result : results) {
			for (RemoteRefUpdate update : result.getRemoteUpdates()) {
				hasUpdates = true;
				changed |= update.getStatus() == RemoteRefUpdate.Status.OK;
				if (update.getStatus() != RemoteRefUpdate.Status.OK
						&& update.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE)
					throw new IOException(update.getRemoteName() + ": " + update.getStatus()
							+ (update.getMessage() != null ? " - " + update.getMessage() : ""));
			}
		}
		if (!hasUpdates)
			throw new IOException("Git push returned no ref updates");
		return changed;
	}

	public static boolean isAlreadyUpToDate(Git git, ObjectId remote) throws IOException {
		try (RevWalk walk = new RevWalk(git.getRepository())) {
			return walk.isMergedInto(walk.parseCommit(remote),
					walk.parseCommit(git.getRepository().resolve(Constants.HEAD)));
		}
	}

	public static CommitCommand commit(Git git, VCSInfo info) {
		PersonIdent identity = info.getCommitIdentity();
		return git.commit().setAuthor(identity).setCommitter(identity);
	}

	public static RevCommit commitSelected(Git git, VCSInfo info, LocalChanges changes, Set<String> selected,
			String message) throws GitAPIException, IOException {
		changes.validate(git, selected);
		if (message == null || message.isBlank())
			throw new IOException("Enter a commit message");
		if (git.getRepository().getRepositoryState() != RepositoryState.SAFE
				|| !git.status().call().getConflicting().isEmpty())
			throw new IOException("Resolve the current Git operation before committing selected changes");
		Map<String, DirCacheEntry> original = entries(git.getRepository().readDirCache());
		Set<String> paths = changes.selectedPaths(selected);
		Map<String, DirCacheEntry> committed = null;
		try {
			git.add().addFilepattern(".").call();
			Map<String, DirCacheEntry> working = entries(git.getRepository().readDirCache());
			DirCache base = DirCache.newInCore();
			var tree = git.getRepository().resolve("HEAD^{tree}");
			if (tree != null) {
				try (var reader = git.getRepository().newObjectReader()) {
					DirCacheBuilder builder = base.builder();
					builder.addTree(new byte[0], 0, reader, tree);
					builder.finish();
				}
			}
			Map<String, DirCacheEntry> staged = entries(base);
			for (String path : paths) {
				if (working.containsKey(path))
					staged.put(path, working.get(path));
				else
					staged.remove(path);
			}
			byte[] workspace = changes.selectedWorkspace(selected);
			if (!Arrays.equals(LocalChanges.readHead(git, changes.workspacePath()), workspace)) {
				if (workspace == null) {
					staged.remove(changes.workspacePath());
				} else {
					try (var inserter = git.getRepository().newObjectInserter()) {
						DirCacheEntry entry = new DirCacheEntry(changes.workspacePath());
						entry.setFileMode(FileMode.REGULAR_FILE);
						entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, workspace));
						inserter.flush();
						staged.put(changes.workspacePath(), entry);
					}
				}
			}
			writeIndex(git, staged);
			RevCommit result = commit(git, info).setMessage(message).setAllowEmpty(false).call();
			committed = entries(git.getRepository().readDirCache());
			return result;
		} finally {
			if (committed == null) {
				writeIndex(git, original);
			} else {
				Map<String, DirCacheEntry> restored = new HashMap<>(original);
				paths.add(changes.workspacePath());
				for (String path : paths) {
					if (committed.containsKey(path))
						restored.put(path, committed.get(path));
					else
						restored.remove(path);
				}
				writeIndex(git, restored);
			}
		}
	}

	public static RevCommit shelveLocalChanges(Git git, VCSInfo info) throws GitAPIException {
		return git.stashCreate().setPerson(info.getCommitIdentity()).setIncludeUntracked(true)
				.setWorkingDirectoryMessage("MCreator excluded local changes").call();
	}

	public static void dropStash(Git git, RevCommit stash) throws GitAPIException {
		if (stash == null)
			return;
		var stashes = new ArrayList<>(git.stashList().call());
		for (int i = 0; i < stashes.size(); i++) {
			if (stashes.get(i).equals(stash)) {
				git.stashDrop().setStashRef(i).call();
				break;
			}
		}
	}

	public static void restoreLocalChanges(Git git, RevCommit stash, String workspacePath, Set<String> generated)
			throws IOException {
		LocalChangesBackup.restore(git, stash, workspacePath, generated);
	}

	private static Map<String, DirCacheEntry> entries(DirCache cache) {
		Map<String, DirCacheEntry> entries = new HashMap<>();
		for (int i = 0; i < cache.getEntryCount(); i++) {
			DirCacheEntry entry = cache.getEntry(i);
			entries.put(entry.getPathString(), new DirCacheEntry(entry));
		}
		return entries;
	}

	private static void writeIndex(Git git, Map<String, DirCacheEntry> entries) throws IOException {
		DirCache cache = git.getRepository().lockDirCache();
		try {
			DirCacheBuilder builder = cache.builder();
			entries.values().stream().sorted((left, right) -> org.eclipse.jgit.util.Paths.compare(
					left.getRawPath(), 0, left.getRawPath().length, left.getRawMode(),
					right.getRawPath(), 0, right.getRawPath().length, right.getRawMode())).forEach(builder::add);
			if (!builder.commit())
				throw new IOException("Failed to write the Git index");
		} finally {
			cache.unlock();
		}
	}

	public static ObjectId remoteHead(Git git, FetchResult fetchResult) throws IOException {
		String remoteBranch = new BranchConfig(git.getRepository().getConfig(),
				git.getRepository().getBranch()).getMerge();
		Ref remoteRef = fetchResult.getAdvertisedRef(remoteBranch != null ? remoteBranch
				: git.getRepository().getFullBranch());
		return remoteRef != null ? remoteRef.getObjectId() : null;
	}

	public static void merge(Git git, MergeCommand command, VCSInfo info) throws GitAPIException, IOException {
		MergeResult result = command.setCommit(false).call();
		if (result.getMergeStatus() == MergeResult.MergeStatus.MERGED_NOT_COMMITTED)
			commit(git, info).setMessage(git.getRepository().readMergeCommitMsg()).call();
		else if (!result.getMergeStatus().isSuccessful()
				&& result.getMergeStatus() != MergeResult.MergeStatus.CONFLICTING)
			throw new IOException("Git merge failed: " + result.getMergeStatus());
	}

	public static void mergeRemote(Git git, ObjectId remote, VCSInfo info, ProgressMonitor monitor)
			throws GitAPIException, IOException {
		MergeCommand.FastForwardMode.Merge mode = git.getRepository().getConfig()
				.getEnum(MergeCommand.FastForwardMode.Merge.values(), "pull", null, "ff");
		merge(git, git.merge().include(remote).setProgressMonitor(monitor)
				.setFastForward(mode != null ? MergeCommand.FastForwardMode.valueOf(mode) : null), info);
	}

}
