package net.mcreator.vcs.util;

import net.mcreator.element.GeneratableElement;
import net.mcreator.element.ModElementType;
import net.mcreator.generator.Generator;
import net.mcreator.generator.template.TemplateGeneratorException;
import net.mcreator.plugin.PluginLoader;
import net.mcreator.preferences.PreferencesManager;
import net.mcreator.preferences.data.PreferencesData;
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.workspace.VCSInfo;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.StashApplyFailureException;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class WorkspaceSyncTransactionTest extends SwingTestSupport {

	@TempDir Path directory;
	private final VCSInfo info = new VCSInfo("", "", null, true);

	@BeforeAll static void initializeWorkspace() {
		PreferencesManager.PREFERENCES = new PreferencesData();
		if (PluginLoader.INSTANCE == null)
			PluginLoader.initInstance();
		if (ModElementType.UNKNOWN == null)
			ModElementType.UNKNOWN = new ModElementType<>("unknown", null, (a, b, c) -> null,
					GeneratableElement.Unknown.class);
	}

	@ParameterizedTest
	@ValueSource(strings = { "generation", "commit", "stash", "merge", "model", "finalCommit", "excluded", "runtime" })
	void ordinaryFailuresRestoreTheWholeLocalTransaction(String phase) throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace(); Git remote = remote(git)) {
			write("previous.txt", "older stash");
			RevCommit previous = VCSCommits.shelveLocalChanges(git, info);
			RevCommit original = head(git);
			String originalGenerator = workspace.getGenerator().getGeneratorName();
			write("tracked.txt", "staged work");
			git.add().addFilepattern("tracked.txt").call();
			write("tracked.txt", "unstaged work");
			write("elements/Unfinished.mod.json", "{}");
			write("ignored/generated.txt", "original ignored bytes");
			byte[] index = Files.readAllBytes(root().resolve(".git/index"));
			Map<String, String> originalFiles = files();
			LocalChanges changes = changes(git);
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			Path backup = transaction.backupDirectory();

			Exception failure = assertThrows(Exception.class, () -> {
				try (transaction) {
					write("ignored/generated.txt", "partly generated");
					if (phase.equals("generation"))
						throw new IOException(new TemplateGeneratorException("test generation failure"));
					VCSCommits.commitSelected(git, info, changes, changes.groups().stream()
							.filter(group -> group.paths().contains("tracked.txt"))
							.map(LocalChanges.Group::id).collect(Collectors.toSet()), "selected work");
					failAt(phase, "commit");
					assertNotNull(transaction.shelveLocalChanges(info));
					failAt(phase, "stash");
					VCSCommits.fetchAndMerge(git, info, null, null, (repository, conflicts, handles, dryRun) -> {
						write("ignored/generated.txt", "partial merge");
						failAt(phase, "merge");
						return false;
					});
					workspace.getWorkspaceSettings().setAuthor("incoming author");
					workspace.switchGenerator("incoming-generator");
					failAt(phase, "model");
					CheckedWorkspaceIO.save(workspace);
					write("integrated.txt", "integrated work");
					commit(git);
					failAt(phase, "finalCommit");
					if (phase.equals("runtime"))
						throw new IllegalStateException("test runtime failure");
					write("elements/Unfinished.mod.json", "{\"incoming\":true}");
					commit(git);
					transaction.complete(changes);
				}
			});

			assertEquals(0, failure.getSuppressed().length);
			if (phase.equals("generation"))
				assertInstanceOf(TemplateGeneratorException.class, failure.getCause());
			else if (phase.equals("runtime"))
				assertInstanceOf(IllegalStateException.class, failure);
			else if (phase.equals("excluded"))
				assertInstanceOf(StashApplyFailureException.class, failure.getCause());
			else
				assertEquals("test failure after " + phase, failure.getMessage());
			assertEquals(original, git.getRepository().resolve("HEAD"));
			assertArrayEquals(index, Files.readAllBytes(root().resolve(".git/index")));
			assertEquals(originalFiles, files());
			assertEquals("original author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals(originalGenerator, workspace.getGenerator().getGeneratorName());
			assertEquals(RepositoryState.SAFE, git.getRepository().getRepositoryState());
			assertEquals(List.of(previous), new ArrayList<>(git.stashList().call()));
			assertFalse(Files.exists(backup));
		}
	}

	@Test void ordinaryFailureAfterFastForwardRecoversHeadAndIgnoredFiles() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace(); Git remote = remote(git)) {
			RevCommit original = head(git), incoming = head(remote);
			write("ignored/generated.txt", "original ignored bytes");
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			IOException failure = assertThrows(IOException.class, () -> {
				try (transaction) {
					VCSCommits.fetchAndMerge(git, info, null, null, (repository, conflicts, handles, dryRun) -> {
						assertEquals(incoming, git.getRepository().resolve("HEAD"));
						write("ignored/generated.txt", "overwritten during merge");
						throw new IOException("ordinary merge failure");
					});
				}
			});
			assertEquals("ordinary merge failure", failure.getMessage());
			assertEquals(original, git.getRepository().resolve("HEAD"));
			assertEquals("original ignored bytes", Files.readString(root().resolve("ignored/generated.txt")));
			assertFalse(Files.exists(root().resolve("incoming.txt")));
			assertFalse(Files.exists(transaction.backupDirectory()));
		}
	}

	@Test void failedRecoveryRetainsAndIdentifiesCheckpointAndStashUntilRetry() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			write("notes.txt", "excluded work");
			write("ignored/generated.txt", "original ignored bytes");
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			Path backup = transaction.backupDirectory(), lock = root().resolve(".git/index.lock");
			RevCommit excluded = transaction.shelveLocalChanges(info);
			IOException original = new IOException("ordinary sync failure");
			try {
				IOException failure = assertThrows(IOException.class, () -> {
					try (transaction) {
						write("ignored/generated.txt", "partially overwritten");
						Files.createFile(lock);
						throw original;
					}
				});
				assertSame(original, failure);
				assertEquals(1, failure.getSuppressed().length);
				String recoveryMessage = failure.getSuppressed()[0].getMessage();
				assertTrue(recoveryMessage.contains(backup.toString()));
				assertTrue(recoveryMessage.contains(excluded.name()));
				assertEquals("original ignored bytes", Files.readString(backup.resolve("files/ignored/generated.txt")));
				assertEquals("excluded work", Files.readString(backup.resolve("files/notes.txt")));
				assertEquals(List.of(excluded), new ArrayList<>(git.stashList().call()));
			} finally {
				Files.deleteIfExists(lock);
				transaction.close();
			}
			assertFalse(Files.exists(backup));
			assertEquals("original ignored bytes", Files.readString(root().resolve("ignored/generated.txt")));
			assertEquals("excluded work", Files.readString(root().resolve("notes.txt")));
			assertTrue(git.stashList().call().isEmpty());
		}
	}

	@Test void failedModelRecoveryKeepsCheckpointEvenAfterDiskRecovery() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			Path backup = transaction.backupDirectory();
			write("tracked.txt", "partial work");
			workspace.getWorkspaceSettings().setModElementsPackage("org.example.incoming");
			workspace.switchGenerator(workspace.getGenerator().getGeneratorName());
			Generator modifiedGenerator = workspace.getGenerator();
			workspace.failReload = true;
			try {
				IOException failure = assertThrows(IOException.class, transaction::close);
				assertTrue(failure.getMessage().contains(backup.toString()));
				assertTrue(Files.isRegularFile(backup.resolve("files/tracked.txt")));
			} finally {
				workspace.failReload = false;
				transaction.close();
			}
			assertFalse(Files.exists(backup));
			assertNotSame(modifiedGenerator, workspace.getGenerator());
			assertTrue(git.status().call().isClean());
		}
	}

	@Test void excludedStashSurvivesModelReloadFailureAfterReapplication() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			write("notes.txt", "excluded work");
			LocalChanges changes = changes(git);
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			RevCommit excluded = transaction.shelveLocalChanges(info);
			workspace.failReload = true;
			try {
				IOException failure = assertThrows(IOException.class, () -> {
					try (transaction) {
						transaction.complete(changes);
					}
				});
				assertEquals(1, failure.getSuppressed().length);
				assertTrue(failure.getSuppressed()[0].getMessage().contains(excluded.name()));
				assertTrue(Files.exists(transaction.backupDirectory()));
				assertEquals(List.of(excluded), new ArrayList<>(git.stashList().call()));
			} finally {
				workspace.failReload = false;
				transaction.close();
			}
			assertEquals("excluded work", Files.readString(root().resolve("notes.txt")));
			assertTrue(git.stashList().call().isEmpty());
			assertFalse(Files.exists(transaction.backupDirectory()));
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void completedLocalSyncRestoresExcludedWorkAndSurvivesPushFailure(boolean pushFails) throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace(); Git remote = remote(git)) {
			write("notes.txt", "excluded work");
			LocalChanges changes = changes(git);
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			RevCommit integrated;
			try (transaction) {
				assertNotNull(transaction.shelveLocalChanges(info));
				VCSCommits.fetchAndMerge(git, info, null, null, (repository, conflicts, handles, dryRun) -> false);
				write("integrated.txt", "completed local integration");
				integrated = commit(git);
				transaction.complete(changes);
			}
			assertEquals("excluded work", Files.readString(root().resolve("notes.txt")));
			assertTrue(git.stashList().call().isEmpty());
			assertFalse(Files.exists(transaction.backupDirectory()));
			if (pushFails) {
				git.getRepository().getConfig().setString("remote", "origin", "url", directory.resolve("missing").toUri().toString());
				assertThrows(Exception.class, () -> VCSBranches.push(git, VCSBranches.currentBranch(git),
						VCSBranches.syncTarget(git), null, null));
			} else {
				remote.checkout().setCreateBranch(true).setName("parking").call();
				assertTrue(VCSBranches.push(git, VCSBranches.currentBranch(git), VCSBranches.syncTarget(git), null, null));
				assertEquals(integrated, remote.getRepository().resolve("refs/heads/main"));
			}
			assertEquals(integrated, git.getRepository().resolve("HEAD"));
			assertEquals("completed local integration", Files.readString(root().resolve("integrated.txt")));
			assertEquals("excluded work", Files.readString(root().resolve("notes.txt")));
		}
	}

	@Test void cancellationBeforeCommitRestoresGeneratedFiles() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			write("ignored/generated.txt", "original ignored bytes");
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			assertThrows(SyncAbortedException.class, () -> {
				try (transaction) {
					write("ignored/generated.txt", "generated before cancellation");
					throw new SyncAbortedException();
				}
			});
			assertEquals("original ignored bytes", Files.readString(root().resolve("ignored/generated.txt")));
			assertFalse(Files.exists(transaction.backupDirectory()));
		}
	}

	@ParameterizedTest @ValueSource(strings = { "generator", "modid", "package", "dependencies" })
	void recoveryRestoresWorkspaceBindingAndGeneratorRuntime(String setting) throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			String originalGenerator = workspace.getGenerator().getGeneratorName();
			String originalPackage = workspace.getWorkspaceSettings().getModElementsPackage();
			Map<String, String> originalFiles = files();
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			Generator modifiedGenerator;
			try (transaction) {
				if (setting.equals("generator"))
					workspace.switchGenerator("incoming-generator");
				else if (setting.equals("package"))
					workspace.getWorkspaceSettings().setModElementsPackage("org.example.incoming");
				else if (setting.equals("dependencies"))
					workspace.getWorkspaceSettings().setMCreatorDependencies(Set.of("incoming-api"));
				else {
					Workspace data = new Workspace(new WorkspaceSettings("incoming")) {};
					data.getWorkspaceSettings().setCurrentGenerator(originalGenerator);
					workspace.loadStoredDataFrom(data);
					workspace.bindToNewWorkspaceFile(root().resolve("incoming.mcreator").toFile());
				}
				modifiedGenerator = workspace.getGenerator();
			}
			assertEquals("test", workspace.getWorkspaceSettings().getModID());
			assertEquals(root().resolve("test.mcreator").toFile(), workspace.getFileManager().getWorkspaceFile());
			assertEquals(originalPackage, workspace.getWorkspaceSettings().getModElementsPackage());
			assertEquals(originalGenerator, workspace.getGenerator().getGeneratorName());
			assertNotSame(modifiedGenerator, workspace.getGenerator());
			assertEquals(originalFiles, files());
			assertTrue(git.status().call().isClean());
		}
	}

	@Test void unsafeBranchChangeRetainsCheckpointWithoutRebindingOrDeletingOtherWork() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			WorkspaceSyncTransaction transaction = new WorkspaceSyncTransaction(git, workspace);
			Path backup = transaction.backupDirectory(), otherFile = root().resolve("incoming.mcreator");
			workspace.bindToNewWorkspaceFile(otherFile.toFile());
			git.checkout().setCreateBranch(true).setName("other").call();
			write("incoming.mcreator", "other branch workspace data");
			try {
				IOException failure = assertThrows(IOException.class, transaction::close);
				assertTrue(failure.getMessage().contains(backup.toString()));
				assertEquals(otherFile.toFile(), workspace.getFileManager().getWorkspaceFile());
				assertEquals("other branch workspace data", Files.readString(otherFile));
				assertTrue(Files.exists(backup));
			} finally {
				git.checkout().setName("main").call();
				transaction.close();
			}
			assertEquals(root().resolve("test.mcreator").toFile(), workspace.getFileManager().getWorkspaceFile());
			assertTrue(git.status().call().isClean());
			assertFalse(Files.exists(backup));
		}
	}

	@Test void progressTaskRecoversBeforeReportingAnOrdinaryFailure() throws Exception {
		try (Git git = repository(); TestWorkspace workspace = workspace()) {
			write("ignored/generated.txt", "original ignored bytes");
			DialogProgressMonitor monitor = onSwingThread(() -> new DialogProgressMonitor(null, "Sync"));
			WorkspaceSyncTransaction transaction = DialogProgressMonitor.runTask(monitor, "TransactionTest-Backup",
					() -> new WorkspaceSyncTransaction(git, workspace));
			IOException failure = assertThrows(IOException.class, () -> {
				try (AutoCloseable recovery = () -> DialogProgressMonitor.runTask(monitor, "TransactionTest-Restore", () -> {
					transaction.close();
					return null;
				})) {
					write("ignored/generated.txt", "partial generation");
					throw new IOException("ordinary failure");
				}
			});
			assertEquals("ordinary failure", failure.getMessage());
			assertEquals(0, failure.getSuppressed().length);
			assertEquals("original ignored bytes", Files.readString(root().resolve("ignored/generated.txt")));
			assertFalse(Files.exists(transaction.backupDirectory()));
		}
	}

	private Path root() {
		return directory.resolve("client");
	}

	private TestWorkspace workspace() throws Exception {
		return new TestWorkspace(root().resolve("test.mcreator").toFile());
	}

	private Git repository() throws Exception {
		Files.createDirectories(root());
		try (TestWorkspace workspace = workspace()) {
			workspace.getWorkspaceSettings().setAuthor("original author");
			CheckedWorkspaceIO.save(workspace);
		}
		write(".gitignore", ".mcreator/\nignored/\n");
		write("tracked.txt", "base");
		Git git = Git.init().setInitialBranch("main").setDirectory(root().toFile()).call();
		commit(git);
		return git;
	}

	private Git remote(Git git) throws Exception {
		Git remote = Git.cloneRepository().setURI(root().toUri().toString())
				.setDirectory(directory.resolve("remote").toFile()).call();
		Files.writeString(remote.getRepository().getWorkTree().toPath().resolve("incoming.txt"), "incoming work");
		commit(remote);
		git.remoteAdd().setName("origin").setUri(new URIish(remote.getRepository().getWorkTree().toURI().toString())).call();
		git.getRepository().getConfig().setString("branch", "main", "remote", "origin");
		git.getRepository().getConfig().setString("branch", "main", "merge", "refs/heads/main");
		git.getRepository().getConfig().save();
		return remote;
	}

	private LocalChanges changes(Git git) throws Exception {
		return LocalChanges.read(git, git.status().call(), "test.mcreator", Set.of());
	}

	private RevCommit commit(Git git) throws Exception {
		git.add().addFilepattern(".").call();
		return VCSCommits.commit(git, info).setAll(true).setMessage("workspace").call();
	}

	private RevCommit head(Git git) throws Exception {
		return git.log().setMaxCount(1).call().iterator().next();
	}

	private void write(String path, String content) throws IOException {
		Path file = root().resolve(path);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
	}

	private Map<String, String> files() throws IOException {
		Map<String, String> files = new TreeMap<>();
		try (var paths = Files.walk(root())) {
			for (Path file : paths.filter(Files::isRegularFile).filter(path -> !path.startsWith(root().resolve(".git"))).toList())
				files.put(root().relativize(file).toString(), Files.readString(file));
		}
		return files;
	}

	private void failAt(String actual, String phase) throws IOException {
		if (actual.equals(phase))
			throw new IOException("test failure after " + phase);
	}

	private static class TestWorkspace extends Workspace {

		private transient boolean failReload;

		TestWorkspace(File file) throws Exception {
			super(new WorkspaceSettings("test"));
			getWorkspaceSettings().setCurrentGenerator("test");
			var constructor = WorkspaceFileManager.class.getDeclaredConstructor(File.class, Workspace.class);
			constructor.setAccessible(true);
			fileManager = constructor.newInstance(file, this);
			generator = new Generator(this);
			if (file.isFile())
				CheckedWorkspaceIO.reload(this);
		}

		@Override public void reloadFromFileSystem() {
			if (failReload)
				throw new IllegalStateException("test model recovery failure");
			super.reloadFromFileSystem();
		}

		@Override public void close() {
			try {
				Field executor = WorkspaceFileManager.class.getDeclaredField("dataSaveExecutor");
				executor.setAccessible(true);
				((ScheduledExecutorService) executor.get(fileManager)).shutdownNow();
				generator.close();
			} catch (ReflectiveOperationException ex) {
				throw new RuntimeException(ex);
			}
		}
	}
}
