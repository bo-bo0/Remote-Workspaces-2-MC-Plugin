package net.mcreator.vcs.util;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.mcreator.vcs.SwingTestSupport;
import net.mcreator.vcs.ui.component.LocalChangesPanel;
import net.mcreator.vcs.ui.dialogs.VCSCommitDialog;
import net.mcreator.vcs.workspace.VCSInfo;
import org.eclipse.jgit.api.CommitCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.*;
import java.awt.Component;
import java.awt.Container;
import java.awt.Window;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class LocalChangesTest extends SwingTestSupport {

	@TempDir Path directory;
	private final VCSInfo info = new VCSInfo("git@example.invalid:owner/repo.git", "", null, true);
	private static final String BASE = """
			{"workspaceSettings":{"author":"base"},"mod_elements":[],"sound_elements":[],"language_map":{"en_us":{}}}
			""";
	private static final String LOCAL = """
			{"workspaceSettings":{"author":"local"},"mod_elements":[
			{"name":"RubySword","metadata":{"files":["src/Sword.java","models/sword.json"]}},
			{"name":"Creature","metadata":{"files":["src/Creature.java"]}}],
			"sound_elements":[{"name":"dragon_roar","files":["roar"]}],"language_map":{"en_us":{"custom":"new"}}}
			""";

	@ParameterizedTest @ValueSource(strings = { "master", "main", "feature/initial" })
	void firstSynchronizationCreatesAndPublishesInitialCommitWithCheckpoint(String branch,
			@TempDir Path remoteDirectory) throws Exception {
		try (Git git = Git.init().setInitialBranch(branch).setDirectory(directory.toFile()).call();
				Git remote = Git.init().setBare(true).setInitialBranch(branch).setDirectory(remoteDirectory.toFile()).call()) {
			git.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteDirectory.toUri().toString())).call();
			git.getRepository().getConfig().setString("branch", "master", "remote", "origin");
			git.getRepository().getConfig().setString("branch", "master", "merge", "refs/heads/master");
			git.getRepository().getConfig().save();
			localFiles();
			RevCommit first;
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				LocalChanges changes = changes(git);
				assertThrows(java.io.IOException.class, () -> VCSCommits.commitSelected(git, info, changes,
						Set.of("element:RubySword"), "incomplete initial workspace"));
				assertNull(git.getRepository().resolve("HEAD"));
				Set<String> all = changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet());
				first = VCSCommits.commitSelected(git, info, changes, all, "initial workspace");
				assertEquals(0, first.getParentCount());
				assertNull(VCSCommits.shelveLocalChanges(git, info));
				assertNull(VCSCommits.fetchAndMerge(git, info, null, null,
						(repository, conflicts, handles, dryRun) -> { fail("Empty remote has nothing to merge"); return false; }));
				backup.complete();
				assertTrue(VCSBranches.push(git, VCSBranches.currentBranch(git), VCSBranches.syncTarget(git), null, null));
			}
			assertEquals(first, remote.getRepository().resolve("refs/heads/" + branch));
			assertEquals(first, git.getRepository().resolve("HEAD"));
			assertEquals(LOCAL, new String(LocalChanges.readHead(remote, "test.mcreator"), StandardCharsets.UTF_8));
			assertEquals("sword and creature", new String(LocalChanges.readHead(remote, "registry.txt"), StandardCharsets.UTF_8));
			assertNotNull(LocalChanges.readHead(remote, "elements/RubySword.mod.json"));
			assertNotNull(LocalChanges.readHead(remote, "elements/Creature.mod.json"));
			assertTrue(git.status().call().isClean());
			assertTrue(git.stashList().call().isEmpty());
			assertEquals(branch, git.getRepository().getBranch());
		}
	}

	@Test void abortAfterSelectedInitialCommitRestoresOriginalUnbornWorkspace() throws Exception {
		try (Git git = Git.init().setInitialBranch("main").setDirectory(directory.toFile()).call()) {
			localFiles();
			git.add().addFilepattern("notes.txt").call();
			write("notes.txt", "unstaged notes");
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			try (WorkspaceSyncBackup backup = new WorkspaceSyncBackup(git)) {
				LocalChanges changes = changes(git);
				Set<String> all = changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet());
				assertThrows(SyncAbortedException.class, () -> {
					VCSCommits.commitSelected(git, info, changes, all, "initial workspace");
					write("registry.txt", "partially regenerated");
					write("new-generated.txt", "new");
					throw new SyncAbortedException();
				});
				backup.restore();
				backup.complete();
			}
			assertNull(git.getRepository().resolve("HEAD"));
			assertEquals("refs/heads/main", git.getRepository().getFullBranch());
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
			assertEquals("unstaged notes", Files.readString(directory.resolve("notes.txt")));
			assertEquals("sword and creature", Files.readString(directory.resolve("registry.txt")));
			assertFalse(Files.exists(directory.resolve("new-generated.txt")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	@Test void groupsDefinitionsGeneratedFilesSoundsAndMetadataWithoutChangingTheIndex() throws Exception {
		try (Git git = repository()) {
			localFiles();
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			LocalChanges changes = changes(git);
			assertEquals(Set.of("element:RubySword", "element:Creature", "sound:dragon_roar", "translations", "workspace", "custom"),
					changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet()));
			assertEquals(Set.of("elements/RubySword.mod.json", "src/Sword.java", "models/sword.json"),
					changes.selectedPaths(Set.of("element:RubySword")));
			assertEquals(Set.of("sounds/roar.ogg"), changes.selectedPaths(Set.of("sound:dragon_roar")));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
		}
	}

	@Test void commitsOnlySelectedElementAndKeepsExcludedBytesAndStaging() throws Exception {
		try (Git git = repository()) {
			localFiles();
			git.add().addFilepattern("notes.txt").call();
			write("notes.txt", "unstaged notes");
			RevCommit commit = VCSCommits.commitSelected(git, info, changes(git), Set.of("element:RubySword"), "Sword ready");
			assertEquals("Sword ready", commit.getFullMessage());
			JsonObject selected = json(LocalChanges.readHead(git, "test.mcreator"));
			assertEquals(1, selected.getAsJsonArray("mod_elements").size());
			assertEquals("RubySword", selected.getAsJsonArray("mod_elements").get(0).getAsJsonObject().get("name").getAsString());
			assertEquals("base", selected.getAsJsonObject("workspaceSettings").get("author").getAsString());
			assertTrue(selected.getAsJsonArray("sound_elements").isEmpty());
			assertTrue(selected.getAsJsonObject("language_map").getAsJsonObject("en_us").isEmpty());
			assertNotNull(LocalChanges.readHead(git, "src/Sword.java"));
			assertNull(LocalChanges.readHead(git, "src/Creature.java"));
			assertNull(LocalChanges.readHead(git, "notes.txt"));
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
			assertEquals("unfinished", Files.readString(directory.resolve("src/Creature.java")));
			assertEquals("unstaged notes", Files.readString(directory.resolve("notes.txt")));
			assertEquals("notes", new String(git.getRepository().open(git.getRepository().readDirCache().getEntry("notes.txt").getObjectId()).getBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test void failedCommitRestoresIndexAndLeavesWorkingFilesUntouched() throws Exception {
		try (Git git = repository()) {
			localFiles();
			git.add().addFilepattern("notes.txt").call();
			var index = git.getRepository().readDirCache();
			var head = git.getRepository().resolve("HEAD");
			Git failing = new Git(git.getRepository()) {
				@Override public CommitCommand commit() {
					return new CommitCommand(getRepository()) {
						@Override public RevCommit call() throws GitAPIException {
							throw new org.eclipse.jgit.api.errors.AbortedByHookException("test", "pre-commit", 1);
						}
					};
				}
			};
			assertThrows(GitAPIException.class, () -> VCSCommits.commitSelected(failing, info, changes(git), Set.of("element:RubySword"), "fail"));
			var restored = git.getRepository().readDirCache();
			assertEquals(index.getEntryCount(), restored.getEntryCount());
			for (int i = 0; i < index.getEntryCount(); i++) {
				assertEquals(index.getEntry(i).getPathString(), restored.getEntry(i).getPathString());
				assertEquals(index.getEntry(i).getObjectId(), restored.getEntry(i).getObjectId());
				assertEquals(index.getEntry(i).getRawMode(), restored.getEntry(i).getRawMode());
			}
			assertEquals(head, git.getRepository().resolve("HEAD"));
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
		}
	}

	@Test void deletedElementUsesHistoricalOwnershipForEveryRemovedFile() throws Exception {
		try (Git git = repository()) {
			localFiles();
			git.add().addFilepattern(".").call();
			VCSCommits.commit(git, info).setMessage("both").call();
			JsonObject current = json(LOCAL.getBytes(StandardCharsets.UTF_8));
			current.getAsJsonArray("mod_elements").remove(0);
			write("test.mcreator", current.toString());
			for (String path : Set.of("elements/RubySword.mod.json", "src/Sword.java", "models/sword.json"))
				Files.delete(directory.resolve(path));
			write("src/Creature.java", "keep unfinished");
			LocalChanges changes = changes(git);
			assertEquals(LocalChanges.Change.DELETED, changes.groups().stream().filter(g -> g.id().equals("element:RubySword")).findFirst().orElseThrow().change());
			VCSCommits.commitSelected(git, info, changes, Set.of("element:RubySword"), "remove sword");
			assertNull(LocalChanges.readHead(git, "src/Sword.java"));
			assertEquals("unfinished", new String(LocalChanges.readHead(git, "src/Creature.java"), StandardCharsets.UTF_8));
			assertEquals("keep unfinished", Files.readString(directory.resolve("src/Creature.java")));
		}
	}

	@Test void rejectsEmptyAndStaleSelectionsWithoutChangingFiles() throws Exception {
		try (Git git = repository()) {
			localFiles();
			LocalChanges changes = changes(git);
			assertThrows(java.io.IOException.class, () -> VCSCommits.commitSelected(git, info, changes, Set.of(), "empty"));
			write("test.mcreator", BASE);
			assertThrows(java.io.IOException.class, () -> VCSCommits.commitSelected(git, info, changes, Set.of("element:RubySword"), "stale"));
			assertEquals(BASE, Files.readString(directory.resolve("test.mcreator")));
		}
	}

	@Test void shelvingExcludedWorkKeepsItOutOfCleanupCommitsAndRestoresItAfterwards() throws Exception {
		try (Git git = repository()) {
			localFiles();
			VCSCommits.commitSelected(git, info, changes(git), Set.of("element:RubySword"), "sword");
			RevCommit stash = VCSCommits.shelveLocalChanges(git, info);
			assertNotNull(stash);
			assertFalse(Files.exists(directory.resolve("src/Creature.java")));
			assertTrue(git.status().call().isClean());
			write("registry.txt", "sword only");
			git.add().addFilepattern(".").call();
			VCSCommits.commit(git, info).setMessage("generated registry").call();
			VCSCommits.restoreLocalChanges(git, stash, "test.mcreator", Set.of("registry.txt"));
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
			assertEquals("unfinished", Files.readString(directory.resolve("src/Creature.java")));
			assertEquals("notes", Files.readString(directory.resolve("notes.txt")));
			assertEquals("sword and creature", Files.readString(directory.resolve("registry.txt")));
			assertNull(LocalChanges.readHead(git, "src/Creature.java"));
			assertTrue(git.stashList().call().isEmpty());
		}
	}

	@Test void restoresExcludedMetadataAlongsideIncomingWorkspaceChanges() throws Exception {
		try (Git git = repository()) {
			localFiles();
			VCSCommits.commitSelected(git, info, changes(git), Set.of("element:RubySword"), "sword");
			RevCommit stash = VCSCommits.shelveLocalChanges(git, info);
			JsonObject remote = json(LocalChanges.readHead(git, "test.mcreator"));
			remote.addProperty("remote", "collaborator work");
			write("test.mcreator", remote.toString());
			write("registry.txt", "remote registry");
			git.add().addFilepattern(".").call();
			VCSCommits.commit(git, info).setMessage("incoming changes").call();
			VCSCommits.restoreLocalChanges(git, stash, "test.mcreator", Set.of("registry.txt"));
			JsonObject restored = json(Files.readAllBytes(directory.resolve("test.mcreator")));
			assertEquals("collaborator work", restored.get("remote").getAsString());
			assertEquals(2, restored.getAsJsonArray("mod_elements").size());
			assertEquals("local", restored.getAsJsonObject("workspaceSettings").get("author").getAsString());
			assertTrue(git.stashList().call().isEmpty());
			assertNull(LocalChanges.readHead(git, "src/Creature.java"));
		}
	}

	@Test void conflictingRestorationKeepsRecoverableStashAndRemoteWorkspaceIntact() throws Exception {
		try (Git git = repository()) {
			localFiles();
			VCSCommits.commitSelected(git, info, changes(git), Set.of("element:RubySword"), "sword");
			RevCommit stash = VCSCommits.shelveLocalChanges(git, info);
			JsonObject remote = json(LocalChanges.readHead(git, "test.mcreator"));
			remote.getAsJsonObject("workspaceSettings").addProperty("author", "remote");
			write("test.mcreator", remote.toString());
			git.add().addFilepattern(".").call();
			VCSCommits.commit(git, info).setMessage("incoming conflict").call();
			var failure = assertThrows(java.io.IOException.class,
					() -> VCSCommits.restoreLocalChanges(git, stash, "test.mcreator", Set.of("registry.txt")));
			assertTrue(failure.getMessage().contains(stash.name()));
			assertEquals(remote, json(Files.readAllBytes(directory.resolve("test.mcreator"))));
			assertTrue(git.stashList().call().contains(stash));
			assertEquals(LOCAL, new String(git.getRepository().open(git.getRepository().resolve(stash.name() + ":test.mcreator")).getBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test void allSelectedIncludesSharedGeneratedFilesAndSoundOnlyExcludesElements() throws Exception {
		try (Git git = repository()) {
			localFiles();
			LocalChanges changes = changes(git);
			Set<String> all = changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet());
			assertTrue(changes.selectedPaths(all).contains("registry.txt"));
			assertArrayEquals(LOCAL.getBytes(StandardCharsets.UTF_8), changes.selectedWorkspace(all));
			VCSCommits.commitSelected(git, info, changes, Set.of("sound:dragon_roar"), "sound");
			assertNotNull(LocalChanges.readHead(git, "sounds/roar.ogg"));
			JsonObject selected = json(LocalChanges.readHead(git, "test.mcreator"));
			assertTrue(selected.getAsJsonArray("mod_elements").isEmpty());
			assertEquals(1, selected.getAsJsonArray("sound_elements").size());
		}
	}

	@Test void checklistSelectsGroupsAndCancelLeavesRepositoryUntouched() throws Exception {
		try (Git git = repository()) {
			localFiles();
			LocalChanges changes = changes(git);
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			onSwingThread(() -> {
				LocalChangesPanel panel = new LocalChangesPanel(null, changes, true);
				List<JCheckBox> boxes = components(panel).stream().filter(JCheckBox.class::isInstance).map(JCheckBox.class::cast).toList();
				JCheckBox creature = boxes.stream().filter(box -> box.getAccessibleContext().getAccessibleName().contains("Creature")).findFirst().orElseThrow();
				creature.doClick();
				assertFalse(panel.getSelectedGroups().contains("element:Creature"));
				assertTrue(panel.getSelectedGroups().contains("element:RubySword"));
				JCheckBox all = boxes.stream().filter(box -> box.getText().equals(net.mcreator.ui.init.L10N.t("dialog.vcs.changes.select_all"))).findFirst().orElseThrow();
				all.doClick();
				assertEquals(changes.groups().size(), panel.getSelectedGroups().size());
				all.doClick();
				assertTrue(panel.getSelectedGroups().isEmpty());
				Timer cancel = new Timer(50, event -> {
					for (Window window : Window.getWindows()) {
						if (window.isShowing())
							for (Component component : components(window))
								if (component instanceof JButton button && button.getText().equals(UIManager.getString("OptionPane.cancelButtonText")))
									button.doClick();
					}
				});
				cancel.start();
				try {
					assertNull(VCSCommitDialog.getVCSCommitDialog(null, null, changes));
				} finally {
					cancel.stop();
				}
				return null;
			});
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
		}
	}

	@Test void remoteReceivesOnlySelectedContentWhileExcludedWorkIsRestored(@TempDir Path remoteDirectory) throws Exception {
		try (Git git = repository(); Git remote = Git.init().setBare(true).setInitialBranch("main")
				.setDirectory(remoteDirectory.toFile()).call()) {
			localFiles();
			LocalChanges changes = changes(git);
			VCSCommits.commitSelected(git, info, changes, Set.of("element:RubySword"), "ready sword");
			RevCommit stash = VCSCommits.shelveLocalChanges(git, info);
			try {
				write("registry.txt", "sword only");
				git.add().addFilepattern(".").call();
				VCSCommits.commit(git, info).setMessage("selected generated files").call();
				VCSCommits.checkPushResults(git.push().setRemote(remoteDirectory.toUri().toString()).add("main").call());
			} finally {
				VCSCommits.restoreLocalChanges(git, stash, changes.workspacePath(), changes.generatedPaths());
			}
			assertEquals("ready", new String(LocalChanges.readHead(remote, "src/Sword.java"), StandardCharsets.UTF_8));
			assertEquals("sword only", new String(LocalChanges.readHead(remote, "registry.txt"), StandardCharsets.UTF_8));
			assertNull(LocalChanges.readHead(remote, "src/Creature.java"));
			assertNull(LocalChanges.readHead(remote, "elements/Creature.mod.json"));
			assertNull(LocalChanges.readHead(remote, "sounds/roar.ogg"));
			assertNull(LocalChanges.readHead(remote, "notes.txt"));
			assertEquals(1, json(LocalChanges.readHead(remote, "test.mcreator")).getAsJsonArray("mod_elements").size());
			assertEquals(LOCAL, Files.readString(directory.resolve("test.mcreator")));
			assertEquals("unfinished", Files.readString(directory.resolve("src/Creature.java")));
		}
	}

	@Test void rejectsPartialWorkspaceMigrationsButAllowsCommittingThemTogether() throws Exception {
		try (Git git = repository()) {
			localFiles();
			JsonObject current = json(LOCAL.getBytes(StandardCharsets.UTF_8));
			current.getAsJsonObject("workspaceSettings").addProperty("currentGenerator", "new_generator");
			write("test.mcreator", current.toString());
			LocalChanges changes = changes(git);
			byte[] index = Files.readAllBytes(directory.resolve(".git/index"));
			assertThrows(java.io.IOException.class,
					() -> VCSCommits.commitSelected(git, info, changes, Set.of("element:RubySword"), "unsafe split"));
			assertArrayEquals(index, Files.readAllBytes(directory.resolve(".git/index")));
			Set<String> all = changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet());
			VCSCommits.commitSelected(git, info, changes, all, "workspace migration");
			assertTrue(git.status().call().isClean());
		}
	}

	@Test void untrackedOnlyFilesCanBeCommittedAndMalformedMetadataIsRejected() throws Exception {
		try (Git git = repository()) {
			write("notes.txt", "new notes");
			LocalChanges changes = changes(git);
			assertEquals(Set.of("custom"), changes.groups().stream().map(LocalChanges.Group::id).collect(Collectors.toSet()));
			VCSCommits.commitSelected(git, info, changes, Set.of("custom"), "new notes");
			assertTrue(git.status().call().isClean());
			write("test.mcreator", "{\"mod_elements\":{}}");
			assertThrows(java.io.IOException.class, () -> changes(git));
			assertEquals("{\"mod_elements\":{}}", Files.readString(directory.resolve("test.mcreator")));
		}
	}

	@Test void groupsSharingChangedFilesMustBeSelectedTogether() throws Exception {
		try (Git git = repository()) {
			localFiles();
			JsonObject current = json(LOCAL.getBytes(StandardCharsets.UTF_8));
			current.getAsJsonArray("sound_elements").add(JsonParser.parseString("{\"name\":\"shared_roar\",\"files\":[\"roar\"]}"));
			write("test.mcreator", current.toString());
			LocalChanges changes = changes(git);
			assertEquals(Set.of("sound:dragon_roar", "sound:shared_roar"), changes.linkedGroups("sound:dragon_roar"));
			assertThrows(java.io.IOException.class,
					() -> VCSCommits.commitSelected(git, info, changes, Set.of("sound:dragon_roar"), "split shared sound"));
			onSwingThread(() -> {
				LocalChangesPanel panel = new LocalChangesPanel(null, changes, true);
				JCheckBox sound = components(panel).stream().filter(JCheckBox.class::isInstance).map(JCheckBox.class::cast)
						.filter(box -> box.getAccessibleContext().getAccessibleName().contains("dragon_roar")).findFirst().orElseThrow();
				sound.doClick();
				assertFalse(panel.getSelectedGroups().contains("sound:dragon_roar"));
				assertFalse(panel.getSelectedGroups().contains("sound:shared_roar"));
				return null;
			});
		}
	}

	private List<Component> components(Container container) {
		List<Component> components = new ArrayList<>();
		for (Component component : container.getComponents()) {
			components.add(component);
			if (component instanceof Container child)
				components.addAll(components(child));
		}
		return components;
	}

	private Git repository() throws Exception {
		Git git = Git.init().setDirectory(directory.toFile()).setInitialBranch("main").call();
		write("test.mcreator", BASE);
		write("registry.txt", "base");
		git.add().addFilepattern(".").call();
		VCSCommits.commit(git, info).setMessage("base").call();
		return git;
	}

	private void localFiles() throws Exception {
		write("test.mcreator", LOCAL);
		write("elements/RubySword.mod.json", "{}");
		write("elements/Creature.mod.json", "{}");
		write("src/Sword.java", "ready");
		write("models/sword.json", "{}");
		write("src/Creature.java", "unfinished");
		write("sounds/roar.ogg", "sound");
		write("notes.txt", "notes");
		write("registry.txt", "sword and creature");
	}

	private LocalChanges changes(Git git) throws Exception {
		return LocalChanges.read(git, git.status().call(), "test.mcreator", Set.of("registry.txt"));
	}

	private void write(String path, String content) throws Exception {
		Path file = directory.resolve(path);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
	}

	private JsonObject json(byte[] bytes) {
		return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
	}
}
