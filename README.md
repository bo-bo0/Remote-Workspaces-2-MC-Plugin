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

- **Selective synchronization**: Choose which changes to share through an organized, checkbox-based interface
- **Safer synchronization**: Cancel conflicts safely, recover from errors, and preserve local work when synchronization fails
- **Improved synchronization reliability**: Pull without local changes and resolve conflicts reliably
- **Better workspace protection**: Prevent the loss of independent changes, translations, and generated project files during merges
- **Safer branches and history**: Protect uncommitted work, improve commit restoration, and preserve local Git history when unlinking workspaces
- **Improved remote branch management**: Automatic branch tracking, safer renaming and deletion, and upstream-aware synchronization
- **Improved repository configuration**: More reliable SSH authentication, custom commit identity, and clearer setup errors
- **Fixed interface issues**: Commit history loading and branch publishing no longer freeze the interface
- **Better user experience**: Clearer error messages and accurate progress indicators

(A huge thanks to the users who reported many of these on the original plugin repository).

**LOCALIZATION WARNING:** This continuation supports all the languages supported by the original plugin, but the Crowdin integration was removed and the new texts were translated with a simple translator, so they may contain mistakes.

## Licenses

This plugin is distributed under the [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0.html) license.

This plugin uses JGit as a dependency, which is distributed under the [EDL-1.0](https://github.com/eclipse-jgit/jgit/blob/master/LICENSE) license.

<div align="center"><b>&copy; bo bo - 2027</b></div>
