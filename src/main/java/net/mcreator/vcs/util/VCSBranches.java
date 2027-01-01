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

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.CheckoutCommand;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.BranchConfig;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchResult;
import org.eclipse.jgit.transport.RefLeaseSpec;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteConfig;

import java.io.IOException;
import java.net.URISyntaxException;

public class VCSBranches {

	public static String remote(Git git) throws IOException {
		String branch = currentBranch(git);
		String remote = new BranchConfig(git.getRepository().getConfig(), branch).getRemote();
		var remotes = git.getRepository().getRemoteNames();
		if (remote != null) {
			if (!remotes.contains(remote))
				throw new IOException("Branch remote is not configured: " + remote);
			return remote;
		}
		if (remotes.contains(Constants.DEFAULT_REMOTE_NAME))
			return Constants.DEFAULT_REMOTE_NAME;
		if (remotes.size() == 1)
			return remotes.iterator().next();
		if (remotes.isEmpty())
			return null;
		throw new IOException("Configure an upstream remote for branch: " + branch);
	}

	public static String currentBranch(Git git) throws IOException {
		String full = git.getRepository().getFullBranch();
		if (full == null || !full.startsWith(Constants.R_HEADS))
			throw new IOException("Select a local branch before managing or synchronizing branches");
		return full.substring(Constants.R_HEADS.length());
	}

	public static RemoteBranch syncTarget(Git git) throws IOException {
		String remote = remote(git);
		if (remote == null)
			throw new IOException("No remote is configured");
		String branch = currentBranch(git);
		String merge = new BranchConfig(git.getRepository().getConfig(), branch).getMerge();
		if (merge == null)
			merge = Constants.R_HEADS + branch;
		if (!merge.startsWith(Constants.R_HEADS) || !Repository.isValidRefName(merge))
			throw new IOException("Invalid upstream branch: " + merge);
		return new RemoteBranch(remote, merge);
	}

	public static String create(Git git, String name) throws GitAPIException, IOException {
		String remote = remote(git);
		git.checkout().setName(name).setCreateBranch(true).setStartPoint(Constants.HEAD)
				.setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.NOTRACK).call();
		return remote;
	}

	public static void fetchAll(Git git, CredentialsProvider credentials, ProgressMonitor monitor)
			throws GitAPIException {
		for (String remote : git.getRepository().getRemoteNames())
			git.fetch().setRemote(remote).setRemoveDeletedRefs(true).setCredentialsProvider(credentials)
					.setProgressMonitor(monitor).call();
	}

	public static boolean push(Git git, String branch, RemoteBranch target, CredentialsProvider credentials,
			ProgressMonitor monitor) throws GitAPIException, IOException {
		boolean changed = VCSCommits.checkPushResults(git.push().setRemote(target.remote())
				.setRefSpecs(new RefSpec(Constants.R_HEADS + branch + ":" + target.branch()))
				.setCredentialsProvider(credentials).setProgressMonitor(monitor).call());
		track(git, branch, target);
		return changed;
	}

	private static void track(Git git, String branch, RemoteBranch target) throws IOException {
		var config = git.getRepository().getConfig();
		String oldRemote = config.getString("branch", branch, "remote");
		String oldMerge = config.getString("branch", branch, "merge");
		if (target.remote().equals(oldRemote) && target.branch().equals(oldMerge))
			return;
		config.setString("branch", branch, "remote", target.remote());
		config.setString("branch", branch, "merge", target.branch());
		try {
			config.save();
		} catch (IOException ex) {
			if (oldRemote == null)
				config.unset("branch", branch, "remote");
			else
				config.setString("branch", branch, "remote", oldRemote);
			if (oldMerge == null)
				config.unset("branch", branch, "merge");
			else
				config.setString("branch", branch, "merge", oldMerge);
			throw new IOException("Remote update succeeded, but upstream settings could not be saved for branch: " + branch, ex);
		}
	}

	public static void rename(Git git, String name, CredentialsProvider credentials, ProgressMonitor monitor)
			throws GitAPIException, IOException {
		String oldName = currentBranch(git);
		if (oldName.equals(name))
			return;
		String newRef = Constants.R_HEADS + name;
		if (!Repository.isValidRefName(newRef) || git.getRepository().exactRef(newRef) != null)
			throw new IOException("Invalid or existing branch: " + name);
		BranchConfig tracking = new BranchConfig(git.getRepository().getConfig(), oldName);
		if (tracking.getRemote() == null || tracking.getMerge() == null || ".".equals(tracking.getRemote())) {
			git.branchRename().setNewName(name).call();
			return;
		}
		RemoteBranch old = syncTarget(git);
		if (old.branch().equals(newRef)) {
			git.branchRename().setNewName(name).call();
			return;
		}
		FetchResult fetched = git.fetch().setRemote(old.remote()).setCredentialsProvider(credentials)
				.setProgressMonitor(monitor).call();
		Ref remoteRef = fetched.getAdvertisedRef(old.branch());
		if (remoteRef == null || remoteRef.isSymbolic())
			throw new IOException("Upstream branch does not exist: " + old.branch());
		if (fetched.getAdvertisedRef(newRef) != null)
			throw new IOException("Remote branch already exists: " + newRef);
		try (RevWalk walk = new RevWalk(git.getRepository())) {
			if (!walk.isMergedInto(walk.parseCommit(remoteRef.getObjectId()),
					walk.parseCommit(git.getRepository().resolve(Constants.HEAD))))
				throw new IOException("Sync incoming remote commits before renaming: " + old.branch());
		}
		git.branchRename().setNewName(name).call();
		try {
			VCSCommits.checkPushResults(git.push().setRemote(old.remote()).setAtomic(true)
					.setRefSpecs(new RefSpec(newRef + ":" + newRef), new RefSpec(":" + old.branch()))
					.setRefLeaseSpecs(new RefLeaseSpec(newRef, ObjectId.zeroId().name()),
							new RefLeaseSpec(old.branch(), remoteRef.getObjectId().name()))
					.setCredentialsProvider(credentials).setProgressMonitor(monitor).call());
		} catch (GitAPIException | IOException | RuntimeException ex) {
			try {
				git.branchRename().setNewName(oldName).call();
			} catch (GitAPIException | RuntimeException rollback) {
				ex.addSuppressed(rollback);
			}
			throw ex;
		}
		track(git, name, new RemoteBranch(old.remote(), newRef));
	}

	public static void checkout(Git git, String name) throws GitAPIException, IOException, URISyntaxException {
		Ref ref = git.getRepository().exactRef(name);
		if (ref == null || ref.getObjectId() == null || ref.isSymbolic())
			throw new IOException("Unknown branch: " + name);
		CheckoutCommand command = git.checkout();
		if (name.startsWith(Constants.R_HEADS)) {
			command.setName(name.substring(Constants.R_HEADS.length()));
		} else if (name.startsWith(Constants.R_REMOTES)) {
			RemoteBranch remote = remoteBranch(git, name);
			String local = remote.branch().substring(Constants.R_HEADS.length());
			if (git.getRepository().exactRef(Constants.R_HEADS + local) == null) {
				command.setName(local).setCreateBranch(true).setStartPoint(name)
						.setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK);
			} else {
				BranchConfig tracking = new BranchConfig(git.getRepository().getConfig(), local);
				if (!remote.remote().equals(tracking.getRemote()) || !remote.branch().equals(tracking.getMerge()))
					throw new IOException("Local branch already exists with different tracking: " + local);
				command.setName(local);
			}
		} else {
			throw new IOException("Not a branch: " + name);
		}
		command.call();
	}

	public static void delete(Git git, Ref ref, CredentialsProvider credentials, ProgressMonitor monitor)
			throws GitAPIException, IOException, URISyntaxException {
		if (!ref.getName().startsWith(Constants.R_REMOTES)) {
			deleteLocal(git, ref.getName());
			return;
		}
		RemoteBranch target = remoteBranch(git, ref.getName());
		if (ref.isSymbolic())
			throw new IOException("Cannot delete a symbolic remote branch: " + ref.getName());
		VCSCommits.checkPushResults(git.push().setRemote(target.remote())
				.setRefSpecs(new RefSpec(":" + target.branch())).setCredentialsProvider(credentials)
				.setProgressMonitor(monitor).call());
		git.fetch().setRemote(target.remote()).setRemoveDeletedRefs(true).setCredentialsProvider(credentials)
				.setProgressMonitor(monitor).call();
	}

	public static RemoteBranch remoteBranch(Git git, String name) throws IOException, URISyntaxException {
		RemoteBranch result = null;
		for (RemoteConfig remote : RemoteConfig.getAllRemoteConfigs(git.getRepository().getConfig())) {
			for (RefSpec spec : remote.getFetchRefSpecs()) {
				if (spec.matchDestination(name)) {
					String branch = spec.expandFromDestination(name).getSource();
					RemoteBranch candidate = new RemoteBranch(remote.getName(), branch);
					if (branch == null || !branch.startsWith(Constants.R_HEADS)
							|| result != null && !result.equals(candidate))
						throw new IOException("Ambiguous remote branch: " + name);
					result = candidate;
				}
			}
		}
		if (result == null)
			throw new IOException("Unknown remote branch: " + name);
		return result;
	}

	public record RemoteBranch(String remote, String branch) {}

	public static void deleteLocal(Git git, String name) throws GitAPIException {
		git.branchDelete().setBranchNames(name).setForce(true).call();
	}
}
