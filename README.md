# Claude-code-ui

[![Twitter Follow](https://img.shields.io/badge/follow-%40JBPlatform-1DA1F2?logo=twitter)](https://twitter.com/JBPlatform)
[![Developers Forum](https://img.shields.io/badge/JetBrains%20Platform-Join-blue)][jb:forum]

## Connect repository to GitHub

1. [Create a new repository](https://github.com/new) on GitHub.
2. Run the following commands to initialize and push this project to the repository created in step 1:

```bash
git init
git add .
git commit -m "Initial commit"
git branch -M main
git remote add origin https://github.com/<username>/<repository>.git
git push -u origin main
```

3. Configure publishing [secrets](https://docs.github.com/en/actions/security-guides/encrypted-secrets) in the GitHub
   repository settings:

| Secret                 | Description                                                                                                |
|------------------------|------------------------------------------------------------------------------------------------------------|
| `PUBLISH_TOKEN`        | JetBrains Marketplace token — [generate here](https://plugins.jetbrains.com/author/me/tokens)              |
| `CERTIFICATE_CHAIN`    | Plugin signing certificate chain ([docs](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html)) |
| `PRIVATE_KEY`          | Plugin signing private key                                                                                 |
| `PRIVATE_KEY_PASSWORD` | Password for the private key                                                                               |

## Overview

**Claude Code UI** brings a Claude Code–style agent into IntelliJ IDEA. It uses the Claude models in your
**GitHub Copilot** subscription, so you don't need an Anthropic API key.

- **Sign-in:** reuses your existing GitHub Copilot login from `~/.config/github-copilot/auth.db`, `apps.json` or `hosts.json`.
  If no login is found, it falls back to a GitHub device sign-in, and the token is stored in the IDE password safe.
- **Model switcher:** lists the Claude models your Copilot plan offers (Sonnet, Opus, Haiku) and streams replies token by token.
  Extended thinking is optional.
- **Agent loop:** Claude can read, list, glob, grep, edit and write files and run shell commands inside the project root.
  Before it edits a file or runs a command, it asks for approval with **Allow**, **Deny**, or **Allow for session**,
  and shows an inline diff for file changes.
- **Tool window:** the **Claude Code** tool window on the right shows the conversation with collapsible tool-call cards,
  syntax-highlighted code blocks with a Copy button, and file links.
  It also has an active-file/selection context chip, Stop (Esc), New Session, and `/clear` and `/help`.
- **Project instructions:** `CLAUDE.md`, `AGENTS.md` and `.github/copilot-instructions.md` are added to the system prompt.

Settings are in the tool window's gear menu: Extended Thinking, Thinking Effort, Attach Editor Context, Reload Models,
Sign In, and Sign Out.

## Security and privacy

- **No credentials in the plugin.** At runtime it reads the user's own Copilot sign-in, or uses the device-flow token stored in
  the IDE password safe. It sends that token only to GitHub (`api.github.com`) and the HTTPS Copilot endpoint GitHub returns.
  The plugin never follows redirects with these tokens, and it ignores GitHub Enterprise entries.
- **Files outside the project are off-limits.** File tools reject paths outside the project root, including paths that go
  through symlinks. Edits and commands always need approval, and the approval buttons don't take keyboard focus.
- **Nothing is loaded from the network while rendering.** Markdown images become plain links and raw HTML is shown as text,
  so a prompt-injected reply can't send data out through image URLs. Links open only if they are `http(s)` or `mailto`.

## Development

Use JDK/JBR 25 to run Gradle.

```bash
./gradlew runIde        # launch a sandbox IDE with the plugin
./gradlew test          # unit, platform and headless UI render tests
./gradlew buildPlugin   # build/distributions/claude-code-ui-*.zip
CLAUDE_CODE_UI_LIVE_TEST=1 ./gradlew test   # also run live end-to-end tests against GitHub Copilot
```

Headless UI snapshots are written to `build/ui-snapshots/`.

## Plugin structure

```
src/main/kotlin/com/uibuilder/claudecodeui/
├── auth/      Copilot credential discovery, device sign-in, token exchange and refresh, auth state
├── api/       Copilot HTTP client, SSE chat-completions streaming, tool-call serialization, Claude model catalog
├── agent/     Agent orchestrator, permission manager, system prompt, workspace sandbox
│   └── tools/ read_file, list_directory, glob, grep, edit_file, write_file, run_command
├── model/     Immutable data models: messages, stream events, tool calls, auth state
├── settings/  Persistent plugin settings
└── ui/        Tool window factory, chat view, message and tool-call cards, header, model selector, prompt input
```

In addition to the configuration files, the most crucial part is the `src` directory, which contains our implementation
and the manifest for our plugin – [plugin.xml][file:plugin.xml].

> [!NOTE]
> To use Java in your plugin, create the `/src/main/java` directory.

The plugin logo is placed in `src/main/resources/META-INF/pluginIcon.svg`.
See [Plugin Logo][docs:logo] for more information and logo requirements.

## Build script

The [build.gradle.kts][file:build.gradle.kts] is the core of the project definition.
It applies three Gradle plugins:

| Plugin                            | Description                                                                      |
|-----------------------------------|----------------------------------------------------------------------------------|
| `org.jetbrains.kotlin.jvm`        | Adds Kotlin support                                                              |
| `org.jetbrains.changelog`         | Simplifies patching the [CHANGELOG.md][file:CHANGELOG.md] file                   |
| `org.jetbrains.intellij.platform` | The [IntelliJ Platform Gradle Plugin][docs:intellij-platform-gradle-plugin-docs] |

The `intellijPlatform` dependencies block selects the IDE to compile against:

```kotlin
intellijIdea("2026.2.5.1")
```

See [Target Versions][docs:target-version] for more information.

The `intellijPlatform` dependencies block also contains a dependency on the platform testing framework:

```kotlin
testFramework(TestFrameworkType.Platform)
```

See [Testing][docs:testing] for more information

## Plugin configuration file

The plugin configuration file is a [plugin.xml][file:plugin.xml] file located in the `src/main/resources/META-INF`
directory.
It provides general information about the plugin, its dependencies, extensions, and listeners.

You can read more about this file in the [Plugin Configuration File][docs:plugin.xml] section of our documentation.

### Plugin ID and name

Generated plugin ID and name may require adjustment.

These values are generated based on _Group ID_ and _Artifact ID_ provided in the IDE Plugin wizard.
It is recommended to review `<id>` and `<name>` elements in the plugin.xml file, and adjust them if needed.

Please note that Gradle properties `rootProject.name` and `project.group` don't need to match the `<id>` and `<name>`
elements.
There is no IntelliJ Platform-related reason they should as they serve different functions.

## Predefined Run/Debug configurations

Within the default project structure, there is a `.run` directory provided containing predefined *Run/Debug
configurations* that expose corresponding Gradle tasks:

| Configuration name  | Description                                                                                                                                                                           |
|---------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Run IDE with Plugin | Runs [`:runIde`][docs:intellij-platform-gradle-plugin-runIde] IntelliJ Platform Gradle Plugin task. Use the *Debug* icon for plugin debugging.                                        |
| Run Tests           | Runs [`:check`][gradle:lifecycle-tasks] Gradle task.                                                                                                                                  |
| Run Verifications   | Runs [`:verifyPlugin`][docs:intellij-platform-gradle-plugin-verifyPlugin] IntelliJ Platform Gradle Plugin task to check the plugin compatibility against the specified IntelliJ IDEs. |

> [!NOTE]
> You can find the logs from the running task in the `idea.log` tab.

## Publishing the plugin

> [!TIP]
> Make sure to follow all guidelines listed in [Publishing a Plugin][docs:publishing] to follow all recommended and
required steps.

Releasing a plugin to [JetBrains Marketplace](https://plugins.jetbrains.com) is a straightforward operation that uses
the `publishPlugin` Gradle task provided by
the [intellij-platform-gradle-plugin][docs:intellij-platform-gradle-plugin-docs].

You can also upload the plugin to the [JetBrains Plugin Repository](https://plugins.jetbrains.com/plugin/upload)
manually via UI.

## GitHub Integration

### GitHub Actions

The project includes [GitHub Actions][https://docs.github.com/en/actions] workflows for automated CI/CD:

| Workflow                                 | Trigger        | Description                                                     |
|------------------------------------------|----------------|-----------------------------------------------------------------|
| [Build](.github/workflows/build.yml)     | Push / PR      | Builds, tests, and verifies the plugin; creates a draft release |
| [Release](.github/workflows/release.yml) | GitHub Release | Publishes the plugin to JetBrains Marketplace                   |

### GitHub issue templates

The project includes GitHub issue templates:

- [Bug Report](.github/ISSUE_TEMPLATE/bug-report.yml)
- [Feature Request](.github/ISSUE_TEMPLATE/feature-request.yml)

See [Syntax for issue forms](https://docs.github.com/en/communities/using-templates-to-encourage-useful-issues-and-pull-requests/syntax-for-issue-forms).

### Dependabot

[Dependabot configuration](.github/dependabot.yml) file enables tracking outdated or vulnerable dependencies.

## Useful links

- [IntelliJ Platform SDK Plugin SDK][docs]
- [IntelliJ Platform Gradle Plugin Documentation][docs:intellij-platform-gradle-plugin-docs]
- [IntelliJ Platform Explorer][jb:ipe]
- [JetBrains Marketplace Quality Guidelines][jb:quality-guidelines]
- [IntelliJ Platform UI Guidelines][jb:ui-guidelines]
- [JetBrains Marketplace Paid Plugins][jb:paid-plugins]
- [IntelliJ SDK Code Samples][gh:code-samples]

[docs]: https://plugins.jetbrains.com/docs/intellij
[docs:plugin.xml]: https://plugins.jetbrains.com/docs/intellij/plugin-configuration-file.html?from=IJPluginReadmeFile
[docs:publishing]: https://plugins.jetbrains.com/docs/intellij/publishing-plugin.html?from=IJPluginReadmeFile
[docs:intellij-platform-gradle-plugin-docs]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html?from=IJPluginReadmeFile
[docs:intellij-platform-gradle-plugin-runIde]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-tasks.html?from=IJPluginReadmeFile#runIde
[docs:intellij-platform-gradle-plugin-verifyPlugin]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-tasks.html?from=IJPluginReadmeFile#verifyPlugin
[docs:logo]: https://plugins.jetbrains.com/docs/intellij/plugin-icon-file.html?from=IJPluginReadmeFile
[docs:target-version]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html?from=IJPluginReadmeFile#target-versions
[docs:testing]: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html?from=IJPluginReadmeFile#testing

[file:build.gradle.kts]: ./build.gradle.kts
[file:CHANGELOG.md]: ./CHANGELOG.md
[file:gradle.properties]: ./gradle.properties
[file:plugin.xml]: ./src/main/resources/META-INF/plugin.xml

[gh:code-samples]: https://github.com/JetBrains/intellij-sdk-code-samples

[gradle:lifecycle-tasks]: https://docs.gradle.org/current/userguide/java_plugin.html#lifecycle_tasks

[jb:github]: https://github.com/JetBrains/.github/blob/main/profile/README.md
[jb:forum]: https://platform.jetbrains.com/
[jb:quality-guidelines]: https://plugins.jetbrains.com/docs/marketplace/quality-guidelines.html
[jb:paid-plugins]: https://plugins.jetbrains.com/docs/marketplace/paid-plugins-marketplace.html
[jb:ipe]: https://jb.gg/ipe
[jb:ui-guidelines]: https://jetbrains.github.io/ui
