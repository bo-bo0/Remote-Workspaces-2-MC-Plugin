<div align="center"><img alt="logo" src="reporesources/logo1000x1000.png" width="200"></div>

# Remote Workspaces 2

<b>Supported MCreator versions</b>: <code>2026.3</code>

A VCS (Version Control System) for MCreator! (Git interface).

This plugin is the continuation (and a fork) of the old Remote workspaces support plugin, it aims to improve the original while trying to keep it as simple.

The core of the plugin was kept, but it was improved to be more user-friendly and to avoid workspace data loss (caused by bugs or user behaviour). Some issues of the original plugin were also solved (problems that I discovered during testing and issues that were never closed on the original plugin's repository).

Started because I had nothing better to do, took more than expected. 

By bo bo.

## Original plugin (Remote workspaces support) info:

"This plugin is the replacement for the old native VCS (Version Control System) support by [MCreator](https://mcreator.net/)."

"After 3 years of being a part of the software, it looked like the remote workspaces system is not popular enough to keep it in the core for any longer. The reason for this may be the fact that the integration only supported a limited set of features the involved system (Git API) could offer. So, as the maintainers did not have the time to dedicate to it, the system was migrated to a Java plugin for it to gain a chance to get more features supported faster than if it was included in the core software."

By Defeatomizer and the MCreator team.

## Changes and improvements from the original plugin:

- **Selective synchronization:** Choose which local changes to share using checkboxes, while keeping unfinished work local
- **Organized workspace changes:** Changes are grouped by mod element, sound, translations, or workspace settings, with recognizable names and icons
- **Safe conflict cancellation:** Abort a synchronization and restore the workspace to its previous state without leaving a partially applied merge
- **Synchronization error recovery:** Restore the previous workspace after local synchronization errors, and keep recovery backups if restoration fails
- **Pull without local changes:** Receive teammates updates even when you have no local changes to share
- **Up-to-date feedback:** Push and pull operations now indicate when everything is already up to date (they just didn't say anything before)
- **Accurate upload status:** Failed uploads are correctly reported as failures
- **Reliable conflict resolution:** Fixed synchronization waiting indefinitely after manual conflict resolution
- **Safer merges:** Prevented independent changes from being lost during merges
- **Translation protection:** Fixed translations disappearing from other languages during synchronization
- **Generated file protection:** Prevented generated project files from being incorrectly overwritten or regenerated from outdated data
- **Uncommitted work protection:** Improved branch switching and deletion to prevent the loss of uncommitted changes
- **Safer history navigation:** Saved pending workspace data before restoring an earlier commit, kept recovery stashes, and restored local state if checkout fails
- **History restoration compatibility:** Restored versions now use the matching workspace generator, with setup checks before building
- **Remote branch deletion fix:** Prevented deletion of the wrong remote branch
- **Automatic branch tracking:** Newly published branches now track their corresponding remote branches
- **Remote branch renaming:** Renaming a tracked local branch now safely updates its remote
- **Upstream-aware synchronization:** Synchronization now respects the configured upstream remote
- **Branch operation feedback:** Branch operation errors are now displayed in dedicated error dialogs
- **Local history preservation:** Unlinking a workspace no longer removes its local Git history
- **Improved SSH authentication:** Fixed SSH key handling and passphrase prompts
- **Clearer repository setup errors:** Improved guidance when an empty repository is required, including instructions for downloading an existing remote workspace
- **Custom commit identity:** Configure the author name and email used in commits independently of your login credentials
- **Faster history loading:** Loading commit history no longer freezes the interface
- **Non-blocking branch publishing:** Publishing branches no longer freezes the interface
- **Accurate progress indicators:** Corrected synchronization progress percentages
- **Improved localization:** Added missing translations across supported languages

(A huge thanks to the users who reported many of these on the original plugin repository).

**LOCALIZATION WARNING:** This continuation supports all the languages supported by the original plugin, but the Crowdin integration was removed and the new texts were translated with a simple translator, so they may contain mistakes.

## Licenses

This plugin is distributed under the [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0.html) license.

This plugin uses JGit as a dependency, which is distributed under the [EDL-1.0](https://github.com/eclipse-jgit/jgit/blob/master/LICENSE) license.

<div align="center"><b>&copy; bo bo - 2027</b></div>
