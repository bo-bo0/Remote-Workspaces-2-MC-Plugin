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
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.workspace.VCSInfo;
import net.mcreator.workspace.Workspace;
import net.mcreator.workspace.WorkspaceFileManager;
import net.mcreator.workspace.settings.WorkspaceSettings;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.merge.MergeStrategy;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;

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
			WorkspaceSettings before = GSONClone.deepClone(workspace.getWorkspaceSettings(), WorkspaceSettings.class);
			Generator previous = workspace.getGenerator();
			HistoryWorkspaceRestore.validate(git, selected, workspace);
			RevCommit recovery = VCSHistory.stashBeforeCheckout(git, info);
			jump(git, selected);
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
			IOException failure = assertThrows(IOException.class, () -> HistoryWorkspaceRestore.validate(git, selected, workspace));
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

	private void jump(Git git, RevCommit selected) throws Exception {
		ObjectId previous = git.getRepository().resolve("HEAD");
		git.checkout().setCreateBranch(true).setName("history").setStartPoint(selected).call();
		VCSCommits.merge(git, git.merge().setStrategy(MergeStrategy.OURS).include(previous)
				.setFastForward(MergeCommand.FastForwardMode.NO_FF).setMessage("restore"), info);
		ObjectId restoration = git.getRepository().resolve("HEAD");
		git.checkout().setName("main").call();
		VCSCommits.merge(git, git.merge().include(restoration), info);
		git.branchDelete().setBranchNames("history").call();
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
