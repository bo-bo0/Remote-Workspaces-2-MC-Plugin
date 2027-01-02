package net.mcreator.vcs.util;

import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.GsonBuilder;
import net.mcreator.element.GeneratableElement;
import net.mcreator.element.ModElementType;
import net.mcreator.generator.Generator;
import net.mcreator.generator.GeneratorConfiguration;
import net.mcreator.generator.setup.WorkspaceGeneratorSetup;
import net.mcreator.io.FileWatcher;
import net.mcreator.plugin.PluginLoader;
import net.mcreator.preferences.PreferencesManager;
import net.mcreator.preferences.data.PreferencesData;
import net.mcreator.ui.init.L10N;
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.workspace.VCSInfo;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.*;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class HistoryWorkspaceRestoreTest extends SwingTestSupport {

	private static final String OLD = "vcs-history-old", CURRENT = "vcs-history-current";
	private final VCSInfo info = new VCSInfo("", "", null, true);
	@TempDir Path root;

	@BeforeAll static void initializeWorkspace() {
		PreferencesManager.PREFERENCES = new PreferencesData();
		if (PluginLoader.INSTANCE == null)
			PluginLoader.initInstance();
		if (ModElementType.UNKNOWN == null)
			ModElementType.UNKNOWN = new ModElementType<>("unknown", null, (a, b, c) -> null,
					GeneratableElement.Unknown.class);
	}

	@BeforeEach void installConfigurations() {
		for (String name : List.of(OLD, CURRENT)) {
			GeneratorConfiguration configuration = new GsonBuilder().setExclusionStrategies(new ExclusionStrategy() {
				@Override public boolean shouldSkipField(FieldAttributes field) {
					return field.getDeclaringClass() == GeneratorConfiguration.class
							&& !Set.of("generatorName", "generatorConfig").contains(field.getName());
				}
				@Override public boolean shouldSkipClass(Class<?> type) { return false; }
			}).create().fromJson(
					"{\"generatorName\":\"" + name + "\",\"generatorConfig\":{\"buildfileversion\":\"shared-version\"}}",
					GeneratorConfiguration.class);
			Generator.GENERATOR_CACHE.put(name, configuration);
		}
	}

	@AfterEach void removeConfigurations() {
		Generator.GENERATOR_CACHE.remove(OLD);
		Generator.GENERATOR_CACHE.remove(CURRENT);
	}

	@Test void historyJumpSwitchesGeneratorBeforeSetupAndPreservesRestoredFilesAndStashes() throws Exception {
		try (TestWorkspace workspace = workspace(OLD); Git git = repository()) {
			write("src/history/Example.java", "historical user code");
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.switchGenerator(CURRENT);
			write("src/history/Example.java", "current user code");
			CheckedWorkspaceIO.save(workspace);
			commit(git);
			WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			write("notes.txt", "older stash");
			RevCommit older = VCSHistory.stashBeforeCheckout(git, info);
			write("notes.txt", "local recovery work");
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			Generator previous = workspace.getGenerator();
			WorkspaceSettings before = HistoryWorkspaceRestore.checkout(git, selected, workspace, info, NullProgressMonitor.INSTANCE);
			RevCommit recovery = git.stashList().call().iterator().next();
			assertEquals("pending author", stashedWorkspace(git, recovery).getWorkspaceSettings().getAuthor());
			List<String> events = new ArrayList<>();
			HistoryWorkspaceRestore.reconcile(workspace, before, () -> {
				assertTrue(SwingUtilities.isEventDispatchThread());
				assertEquals(OLD, workspace.getGenerator().getGeneratorName());
				events.add("switched");
			}, () -> {
				assertTrue(SwingUtilities.isEventDispatchThread());
				assertEquals(OLD, workspace.getGenerator().getGeneratorName());
				events.add("setup");
				WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			});
			assertEquals(List.of("switched", "setup"), events);
			assertEquals(OLD, workspace.getWorkspaceSettings().getCurrentGenerator());
			assertEquals("historical user code", Files.readString(root.resolve("src/history/Example.java")));
			assertEquals(selected.getTree(), git.log().call().iterator().next().getTree());
			assertEquals(List.of(recovery, older), new ArrayList<>(git.stashList().call()));
			assertTrue(git.status().call().isClean());
			assertEquals("main", git.getRepository().getBranch());
			Field closed = FileWatcher.class.getDeclaredField("closed");
			closed.setAccessible(true);
			assertTrue(closed.getBoolean(previous.getFileWatcher()));
			assertFalse(closed.getBoolean(workspace.getGenerator().getFileWatcher()));
		}
	}

	@Test void pendingModelOnlyEditsAreRecoverableAfterSuccessfulHistoryJump() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			workspace.getWorkspaceSettings().setAuthor("historical author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("saved author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit previous = commit(git);
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.getLanguageMap().get("en_us").put("pending.key", "pending translation");
			var variable = new net.mcreator.workspace.elements.VariableElement("pendingVariable");
			variable.setValue(42);
			workspace.addVariableElement(variable);
			workspace.markDirty();
			HistoryWorkspaceRestore.checkout(git, selected, workspace, info, NullProgressMonitor.INSTANCE);
			assertEquals("historical author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals(selected.getTree(), git.log().call().iterator().next().getTree());
			assertTrue(git.status().call().isClean());
			RevCommit recovery = git.stashList().call().iterator().next();
			Workspace stashed = stashedWorkspace(git, recovery);
			assertEquals("pending author", stashed.getWorkspaceSettings().getAuthor());
			assertEquals("pending translation", stashed.getLanguageMap().get("en_us").get("pending.key"));
			assertNotNull(stashed.getVariableElementByName("pendingVariable"));
			git.reset().setMode(ResetCommand.ResetType.HARD).setRef(previous.name()).call();
			git.stashApply().setStashRef(recovery.name()).call();
			CheckedWorkspaceIO.reload(workspace);
			assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals("pending translation", workspace.getLanguageMap().get("en_us").get("pending.key"));
			assertEquals(42d, ((Number) workspace.getVariableElementByName("pendingVariable").getValue()).doubleValue());
			assertOnlyMainBranch(git);
		}
	}

	@Test void failedSaveStopsBeforeIndexStashOrBranchChanges() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			write("notes.txt", "staged notes");
			git.add().addFilepattern("notes.txt").call();
			byte[] index = Files.readAllBytes(root.resolve(".git/index"));
			byte[] saved = Files.readAllBytes(root.resolve("test.mcreator"));
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			write("test.mcreator.lock/keep.txt", "prevent native save");
			assertThrows(IOException.class, () -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info,
					NullProgressMonitor.INSTANCE));
			assertEquals(selected, git.getRepository().resolve(Constants.HEAD));
			assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index")));
			assertArrayEquals(saved, Files.readAllBytes(root.resolve("test.mcreator")));
			assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals("staged notes", Files.readString(root.resolve("notes.txt")));
			assertTrue(git.stashList().call().isEmpty());
			assertOnlyMainBranch(git);
		}
	}

	@ParameterizedTest @ValueSource(strings = { "end1", "jump1", "jump2", "jump3", "jump4", "jump5", "jump6", "begin3", "end3" })
	void historyPhaseFailuresRestorePendingDataFilesIndexAndBranch(String phase) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			workspace.getWorkspaceSettings().setAuthor("historical author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("saved author");
			write("notes.txt", "committed notes");
			CheckedWorkspaceIO.save(workspace);
			RevCommit previous = commit(git);
			write("older.txt", "older stash");
			RevCommit older = VCSHistory.stashBeforeCheckout(git, info);
			write("notes.txt", "staged notes");
			git.add().addFilepattern("notes.txt").call();
			write("notes.txt", "unstaged notes");
			write("untracked.txt", "untracked work");
			write(".mcreator/ignored.txt", "ignored work");
			byte[] index = Files.readAllBytes(root.resolve(".git/index"));
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			IllegalStateException failure = assertThrows(IllegalStateException.class,
					() -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor(event -> {
						if (event.equals(phase))
							throw new IllegalStateException("test history failure: " + phase);
					})));
			assertEquals(0, failure.getSuppressed().length);
			assertEquals(previous, git.getRepository().resolve(Constants.HEAD));
			assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index")));
			assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
			CheckedWorkspaceIO.reload(workspace);
			assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals("staged notes", new String(git.getRepository().open(
					git.getRepository().readDirCache().getEntry("notes.txt").getObjectId()).getBytes(), StandardCharsets.UTF_8));
			assertEquals("unstaged notes", Files.readString(root.resolve("notes.txt")));
			assertEquals("untracked work", Files.readString(root.resolve("untracked.txt")));
			assertEquals("ignored work", Files.readString(root.resolve(".mcreator/ignored.txt")));
			List<RevCommit> stashes = new ArrayList<>(git.stashList().call());
			assertEquals(2, stashes.size());
			assertEquals(older, stashes.getLast());
			assertEquals("pending author", stashedWorkspace(git, stashes.getFirst()).getWorkspaceSettings().getAuthor());
			assertEquals(RepositoryState.SAFE, git.getRepository().getRepositoryState());
			assertOnlyMainBranch(git);
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void concurrentNativeSaveCannotWriteAnObsoleteModelDuringCheckout(boolean fail) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			workspace.getWorkspaceSettings().setAuthor("historical author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("saved author");
			CheckedWorkspaceIO.save(workspace);
			commit(git);
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			CompletableFuture<Void> saved = new CompletableFuture<>();
			CountDownLatch started = new CountDownLatch(1);
			Thread saving = new Thread(() -> {
				started.countDown();
				try {
					workspace.getFileManager().saveWorkspaceDirectlyAndWait();
					saved.complete(null);
				} catch (Throwable ex) {
					saved.completeExceptionally(ex);
				}
			}, "History-TestConcurrentSave");
			ProgressMonitor monitor = monitor(event -> {
				if (!event.equals("jump2"))
					return;
				assertTrue(Thread.holdsLock(workspace.getFileManager()));
				saving.start();
				assertDoesNotThrow(() -> assertTrue(started.await(3, TimeUnit.SECONDS)));
				assertThrows(TimeoutException.class, () -> saved.get(200, TimeUnit.MILLISECONDS));
				assertEquals(Thread.State.BLOCKED, saving.getState());
				if (fail)
					throw new IllegalStateException("test checkout failure");
			});
			try {
				if (fail)
					assertThrows(IllegalStateException.class, () -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor));
				else
					HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor);
			} finally {
				if (saving.getState() != Thread.State.NEW)
					saving.join(3000);
			}
			assertNull(saved.get(3, TimeUnit.SECONDS));
			CheckedWorkspaceIO.reload(workspace);
			assertEquals(fail ? "pending author" : "historical author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals("pending author", stashedWorkspace(git, git.stashList().call().iterator().next())
					.getWorkspaceSettings().getAuthor());
			assertOnlyMainBranch(git);
		}
	}

	@Test void failedRollbackRetainsCheckpointAndRecoveryStashWithPendingData() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			Path lock = root.resolve(".git/index.lock");
			Path backup = null;
			try {
				IllegalStateException failure = assertThrows(IllegalStateException.class,
						() -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor(event -> {
							if (event.equals("jump2")) {
								assertDoesNotThrow(() -> Files.createFile(lock));
								throw new IllegalStateException("test rollback failure");
							}
						})));
				assertEquals(1, failure.getSuppressed().length);
				String template = L10N.t("dialog.vcs.merge_abort_restore_failed", "__BACKUP__");
				String message = failure.getSuppressed()[0].getMessage();
				int marker = template.indexOf("__BACKUP__");
				backup = Path.of(message.substring(marker, message.length() - (template.length() - marker - "__BACKUP__".length())));
				Workspace saved = WorkspaceFileManager.gson.fromJson(Files.readString(backup.resolve("files/test.mcreator")), Workspace.class);
				assertEquals("pending author", saved.getWorkspaceSettings().getAuthor());
				assertTrue(Files.isRegularFile(backup.resolve("git/index")));
				assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
				RevCommit recovery = git.stashList().call().iterator().next();
				assertEquals("pending author", stashedWorkspace(git, recovery).getWorkspaceSettings().getAuthor());
			} finally {
				Files.deleteIfExists(lock);
				if (backup != null) {
					assertEquals(Path.of(System.getProperty("java.io.tmpdir")).toRealPath(), backup.toRealPath().getParent());
					assertTrue(backup.getFileName().toString().startsWith("mcreator-sync-"));
					try (var files = Files.walk(backup)) {
						for (Path file : files.sorted(Comparator.reverseOrder()).toList())
							Files.delete(file);
					}
				}
			}
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void historyRestorationPreservesDetachedHeadOnSuccessAndFailure(boolean fail) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			workspace.getWorkspaceSettings().setAuthor("historical author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("saved author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit previous = commit(git);
			git.checkout().setName(previous.name()).call();
			workspace.getWorkspaceSettings().setAuthor("pending author");
			ProgressMonitor monitor = monitor(event -> {
				if (fail && event.equals("jump5"))
					throw new IllegalStateException("test detached history failure");
			});
			if (fail)
				assertThrows(IllegalStateException.class, () -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor));
			else
				HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor);
			assertFalse(git.getRepository().exactRef(Constants.HEAD).isSymbolic());
			if (fail)
				assertEquals(previous, git.getRepository().resolve(Constants.HEAD));
			else
				assertEquals(selected.getTree(), git.log().call().iterator().next().getTree());
			assertEquals(fail ? "pending author" : "historical author", workspace.getWorkspaceSettings().getAuthor());
			assertEquals(List.of("refs/heads/main"), git.getRepository().getRefDatabase().getRefsByPrefix(Constants.R_HEADS)
					.stream().map(ref -> ref.getName()).toList());
		}
	}

	@Test void olderTemporaryBranchDoesNotBlockHistoryRestorationOrGetDeleted() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.getWorkspaceSettings().setAuthor("current author");
			CheckedWorkspaceIO.save(workspace);
			RevCommit previous = commit(git);
			String older = "tmpHistoryBranch" + selected.name();
			git.branchCreate().setName(older).call();
			HistoryWorkspaceRestore.checkout(git, selected, workspace, info, NullProgressMonitor.INSTANCE);
			assertEquals(previous, git.getRepository().resolve(older));
			assertEquals("main", git.getRepository().getBranch());
			assertEquals(2, git.branchList().call().size());
			assertEquals(selected.getTree(), git.log().call().iterator().next().getTree());
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void renamedHistoricalWorkspaceIsLoadedAndRollbackRestoresOriginalBinding(boolean fail) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			Files.deleteIfExists(root.resolve("test.mcreator"));
			writeWorkspace(settings("historical", OLD));
			RevCommit selected = commit(git);
			Files.delete(root.resolve("historical.mcreator"));
			CheckedWorkspaceIO.save(workspace);
			RevCommit previous = commit(git);
			workspace.getWorkspaceSettings().setAuthor("pending author");
			workspace.markDirty();
			ProgressMonitor monitor = monitor(event -> {
				if (fail && event.equals("end3"))
					throw new IllegalStateException("test renamed workspace failure");
			});
			if (fail) {
				IllegalStateException failure = assertThrows(IllegalStateException.class,
						() -> HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor));
				assertEquals(0, failure.getSuppressed().length);
				assertEquals(previous, git.getRepository().resolve(Constants.HEAD));
				assertFalse(Files.exists(root.resolve("historical.mcreator")));
				assertEquals("pending author", workspace.getWorkspaceSettings().getAuthor());
			} else {
				HistoryWorkspaceRestore.checkout(git, selected, workspace, info, monitor);
				assertEquals(selected.getTree(), git.log().call().iterator().next().getTree());
				assertFalse(Files.exists(root.resolve("test.mcreator")));
			}
			assertEquals(fail ? "test.mcreator" : "historical.mcreator", workspace.getFileManager().getWorkspaceFile().getName());
			assertEquals("pending author", stashedWorkspace(git, git.stashList().call().iterator().next())
					.getWorkspaceSettings().getAuthor());
			assertOnlyMainBranch(git);
		}
	}

	@Test void unavailableHistoricalGeneratorIsRejectedBeforeAnyRepositoryChange() throws Exception {
		try (TestWorkspace workspace = workspace(OLD); Git git = repository()) {
			CheckedWorkspaceIO.save(workspace);
			RevCommit selected = commit(git);
			workspace.switchGenerator(CURRENT);
			CheckedWorkspaceIO.save(workspace);
			ObjectId head = commit(git);
			write("notes.txt", "pending work");
			git.add().addFilepattern("notes.txt").call();
			byte[] index = Files.readAllBytes(root.resolve(".git/index"));
			Generator.GENERATOR_CACHE.remove(OLD);
			IOException failure = assertThrows(IOException.class, () -> HistoryWorkspaceRestore.checkout(git, selected, workspace,
					info, NullProgressMonitor.INSTANCE));
			assertTrue(failure.getMessage().contains(OLD));
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index")));
			assertEquals("pending work", Files.readString(root.resolve("notes.txt")));
			assertTrue(git.stashList().call().isEmpty());
			assertEquals(CURRENT, workspace.getGenerator().getGeneratorName());
		}
	}

	@Test void missingGeneratorAfterPreflightStillBlocksSetupAndBuild() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			WorkspaceSettings before = GSONClone.deepClone(workspace.getWorkspaceSettings(), WorkspaceSettings.class);
			writeWorkspace(settings("test", OLD));
			Generator.GENERATOR_CACHE.remove(OLD);
			assertThrows(IOException.class, () -> HistoryWorkspaceRestore.reconcile(workspace, before,
					() -> fail("Unavailable generator switched"), () -> fail("Unavailable generator setup")));
			assertEquals(CURRENT, workspace.getGenerator().getGeneratorName());
		}
	}

	@ParameterizedTest @ValueSource(booleans = { false, true })
	void incompleteOrThrowingSetupStopsCompletionAndCanBeRetried(boolean throwsError) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			WorkspaceSettings before = GSONClone.deepClone(workspace.getWorkspaceSettings(), WorkspaceSettings.class);
			WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			writeWorkspace(settings("test", OLD));
			assertThrows(Exception.class, () -> HistoryWorkspaceRestore.reconcile(workspace, before, () -> {}, () -> {
				if (throwsError)
					throw new IllegalStateException("test setup failure");
			}));
			assertTrue(WorkspaceGeneratorSetup.shouldSetupBeRan(workspace.getGenerator()));
			assertEquals(OLD, workspace.getGenerator().getGeneratorName());
			HistoryWorkspaceRestore.reconcile(workspace, workspace.getWorkspaceSettings(),
					() -> fail("Retry should keep the selected generator"),
					() -> WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator()));
			assertFalse(WorkspaceGeneratorSetup.shouldSetupBeRan(workspace.getGenerator()));
		}
	}

	@ParameterizedTest @ValueSource(strings = { "modid", "package", "dependencies" })
	void restoredSettingsRefreshRuntimeWithoutMigratingHistoricalFiles(String property) throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			WorkspaceSettings before = GSONClone.deepClone(workspace.getWorkspaceSettings(), WorkspaceSettings.class);
			WorkspaceSettings restored = settings(property.equals("modid") ? "historical" : "test", CURRENT);
			if (property.equals("package"))
				restored.setModElementsPackage("org.example.historical");
			if (property.equals("dependencies"))
				restored.setMCreatorDependencies(Set.of("historical-api"));
			writeWorkspace(restored);
			write("src/historical/Custom.java", "historical locked source");
			write("assets/historical/private.txt", "historical asset");
			WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			Generator previous = workspace.getGenerator();
			List<String> events = new ArrayList<>();
			HistoryWorkspaceRestore.reconcile(workspace, before, () -> events.add("switched"), () -> {
				events.add("setup");
				WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			});
			assertNotSame(previous, workspace.getGenerator());
			assertEquals(List.of("switched", "setup"), events);
			assertEquals(restored.getModID(), workspace.getWorkspaceSettings().getModID());
			assertEquals(restored.getModElementsPackage(), workspace.getWorkspaceSettings().getModElementsPackage());
			assertEquals(restored.getMCreatorDependenciesRaw(), workspace.getWorkspaceSettings().getMCreatorDependenciesRaw());
			assertEquals("historical locked source", Files.readString(root.resolve("src/historical/Custom.java")));
			assertEquals("historical asset", Files.readString(root.resolve("assets/historical/private.txt")));
			assertEquals(restored.getModID() + ".mcreator", workspace.getFileManager().getWorkspaceFile().getName());
		}
	}

	@Test void unchangedRuntimeWithValidSetupDoesNotSwitchOrSetUpAgain() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			CheckedWorkspaceIO.save(workspace);
			WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator());
			Generator previous = workspace.getGenerator();
			HistoryWorkspaceRestore.reconcile(workspace, workspace.getWorkspaceSettings(),
					() -> fail("Unexpected switch"), () -> fail("Unexpected setup"));
			assertSame(previous, workspace.getGenerator());
		}
	}

	@Test void changedSetupVersionRunsSetupWithoutSwitchingMatchingGenerator() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			CheckedWorkspaceIO.save(workspace);
			HistoryWorkspaceRestore.reconcile(workspace, workspace.getWorkspaceSettings(),
					() -> fail("Unexpected switch"),
					() -> WorkspaceGeneratorSetup.completeSetup(workspace.getGenerator()));
			assertFalse(WorkspaceGeneratorSetup.shouldSetupBeRan(workspace.getGenerator()));
		}
	}

	@Test void setupInvalidationFailureDoesNotSwitchOrBuild() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT)) {
			WorkspaceSettings before = GSONClone.deepClone(workspace.getWorkspaceSettings(), WorkspaceSettings.class);
			writeWorkspace(settings("test", OLD));
			write(".mcreator/setupInfo/keep.txt", "keep");
			Generator previous = workspace.getGenerator();
			assertThrows(IOException.class, () -> HistoryWorkspaceRestore.reconcile(workspace, before,
					() -> fail("Unexpected switch"), () -> fail("Unexpected setup")));
			assertSame(previous, workspace.getGenerator());
			assertEquals("keep", Files.readString(root.resolve(".mcreator/setupInfo/keep.txt")));
		}
	}

	@Test void preflightFindsRenamedHistoricalWorkspaceAndRejectsMissingOrInvalidData() throws Exception {
		try (TestWorkspace workspace = workspace(CURRENT); Git git = repository()) {
			Files.deleteIfExists(root.resolve("test.mcreator"));
			writeWorkspace(settings("historical", OLD));
			RevCommit renamed = commit(git);
			assertDoesNotThrow(() -> HistoryWorkspaceRestore.validate(git, renamed, workspace));
			write("historical.mcreator", "{invalid");
			RevCommit invalid = commit(git);
			assertThrows(IOException.class, () -> HistoryWorkspaceRestore.validate(git, invalid, workspace));
			Files.delete(root.resolve("historical.mcreator"));
			RevCommit missing = commit(git);
			assertThrows(IOException.class, () -> HistoryWorkspaceRestore.validate(git, missing, workspace));
		}
	}

	private WorkspaceSettings settings(String modid, String generator) {
		WorkspaceSettings settings = new WorkspaceSettings(modid);
		settings.setCurrentGenerator(generator);
		return settings;
	}

	private TestWorkspace workspace(String generator) throws Exception {
		return new TestWorkspace(root.resolve("test.mcreator").toFile(), settings("test", generator));
	}

	private void writeWorkspace(WorkspaceSettings settings) throws IOException {
		write(settings.getModID() + ".mcreator", WorkspaceFileManager.gson.toJson(new Workspace(settings) {}, Workspace.class));
	}

	private void write(String path, String content) throws IOException {
		Path destination = root.resolve(path);
		Files.createDirectories(destination.getParent());
		Files.writeString(destination, content);
	}

	private Git repository() throws Exception {
		write(".gitignore", ".mcreator/\n");
		return Git.init().setInitialBranch("main").setDirectory(root.toFile()).call();
	}

	private RevCommit commit(Git git) throws Exception {
		git.add().addFilepattern(".").call();
		return VCSCommits.commit(git, info).setAll(true).setMessage("workspace").call();
	}

	private Workspace stashedWorkspace(Git git, RevCommit stash) throws IOException {
		return WorkspaceFileManager.gson.fromJson(new String(git.getRepository().open(
				git.getRepository().resolve(stash.name() + ":test.mcreator")).getBytes(), StandardCharsets.UTF_8), Workspace.class);
	}

	private void assertOnlyMainBranch(Git git) throws Exception {
		assertEquals("main", git.getRepository().getBranch());
		assertEquals(List.of("refs/heads/main"), git.branchList().call().stream().map(ref -> ref.getName()).toList());
	}

	private ProgressMonitor monitor(Consumer<String> event) {
		return new ProgressMonitor() {
			private int task, work;
			@Override public void start(int totalTasks) {}
			@Override public void beginTask(String title, int totalWork) {
				work = 0;
				event.accept("begin" + ++task);
			}
			@Override public void update(int completed) { event.accept("jump" + (work += completed)); }
			@Override public void endTask() { event.accept("end" + task); }
			@Override public boolean isCancelled() { return false; }
			@Override public void showDuration(boolean show) {}
		};
	}

	private static class TestWorkspace extends Workspace {
		TestWorkspace(File file, WorkspaceSettings settings) throws Exception {
			super(settings);
			var constructor = WorkspaceFileManager.class.getDeclaredConstructor(File.class, Workspace.class);
			constructor.setAccessible(true);
			fileManager = constructor.newInstance(file, this);
			generator = new Generator(this);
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
