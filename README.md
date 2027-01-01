<div align="center"><img alt="logo" src="reporesources/logo1000x1000.png" width="200"></div>

# Remote Workspaces 2

A visual Git interface for MCreator!

This plugin is the continuation (and a fork) of the old Remote workspaces support plugin, it aims to improve the original while trying to keep it as simple.

The core of the plugin was kept, but it was improved to be more user friendly. Some issues of the original plugin were also solved (problems that I discovered during testing and issues that were never closed on the original plugin repository).

By bo bo.

## Original plugin (Remote workspaces support) info:

"This plugin is the replacement for the old native VCS (Version Control System) support by [MCreator](https://mcreator.net/)."

By Defeatomizer and the MCreator team.

## Changes and improvements from the original plugin:

- **Choose which changes to share:** Changes are grouped by mod element, sound, translations, or workspace settings, with recognizable names and icons. Use checkboxes to share finished work while keeping other changes local.
- **Cancel conflict resolution safely:** You can abort a synchronization and restore the workspace to its previous state, without leaving a partially applied merge.
- **More reliable synchronization:** Receive teammates' updates even when you have no local changes. Push and pull show a message when everything is already up to date. Failed uploads are reported as failures instead of appearing successful, and manual conflict resolution no longer leaves synchronization waiting indefinitely.
- **Better protection for workspace content:** Fixes prevent independent edits from being lost during merges, translations from disappearing in other languages, and generated project files from being incorrectly overwritten or regenerated from outdated data.
- **Safer branches and history:** Fixes protect uncommitted work when switching or deleting branches, preserve saved local changes when returning to an earlier commit, and prevent deletion of the wrong remote branch. New branches track their published remote branch, tracked branch renames update the remote safely, and synchronization follows the configured upstream remote. Branch operation errors are shown in dialogs. Unlinking a workspace now keeps its local Git history.
- **Improved SSH connections and setup guidance:** SSH authentication handles keys and passphrase prompts correctly. Setup errors explain when an empty repository is required and how to download an existing remote workspace instead.
- **Control your commit identity:** Set the author name and email shown in commits separately from your login details, helping avoid unintentionally sharing personal information.
- **A smoother interface:** History loading and branch publishing avoid freezing the interface, synchronization uses less memory and skips unnecessary work, progress percentages are corrected, and missing translations are filled in across supported languages.

**LOCALIZATION WARNING:** This continuation supports all the languages supported by the original plugin, but the Crowdin integration was removed and the new texts were translated with a simple translator, so they may contain mistakes.

<div align="center"><b>&copy; bo bo - 2027</b></div>
