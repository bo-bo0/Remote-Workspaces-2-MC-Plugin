## Development

Create a local `gradle.properties` and adjust these paths:

```properties
mcreator_path=...
org.gradle.java.installations.paths=...
```

The second path must point to MCreator's JBR for your platform.
Build the plugin with the jar gradle task:

The ZIP is written to `build/libs/remote-workspaces-2-v<plugin version>.zip`.

Run the plugin regression suite with `./gradlew :test`, or
`.\gradlew.bat :test`.

Launch MCreator with the plugin using the runM gradle task.

The previous `runMCreatorWithPlugin` task is available as an alias for
`runM`.


