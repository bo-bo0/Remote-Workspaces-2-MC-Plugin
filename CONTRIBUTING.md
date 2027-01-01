## Development

Create a local `gradle.properties` and adjust these paths:

```properties
mcreator_path=...
org.gradle.java.installations.paths=...
```

The second path must point to MCreator's JBR for your platform.
Build the plugin with the `jar` gradle task:

The ZIP is written to `build/libs/remote-workspaces-2-v<plugin version>.zip`.

Run the plugin regression suite with `./gradlew :test`, or
`.\gradlew.bat :test`.

Launch MCreator with the plugin using the `runM` gradle task.

The previous `runMCreatorWithPlugin` task is available as an alias for
`runM`.

## GitHub

If you encounter a problem you can open an issue here. If you want to improve/fix some parts of the plugin you can open a pull request, but avoid suggesting very large changes at once (in that case it's better to just open an issue describing a possible implementation).
