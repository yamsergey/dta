# DTA — Development Tools for Android

[![Maven Central](https://img.shields.io/maven-central/v/io.github.yamsergey/dta-sidekick)](https://central.sonatype.com/artifact/io.github.yamsergey/dta-sidekick)
[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/31236-dta---development-tools-for-android)](https://plugins.jetbrains.com/plugin/31236-dta---development-tools-for-android)
[![Snyk Security](https://github.com/yamsergey/dta/actions/workflows/snyk-security.yml/badge.svg)](https://github.com/yamsergey/dta/actions/workflows/snyk-security.yml)

DTA lets you and your AI agent see inside a running Android app: its screen as a View and Compose tree, its HTTP and WebSocket traffic with bodies, its data, its runtime state and what happened in what order. The same answers reach Android Studio, the terminal, any MCP client and, through a second icon next to the app, the phone itself. Nothing degraded is hidden: when DTA cannot see something, it says what, why and what to do.

![Searching "osl" in a weather app shows seven cities; DTA's Network, Timeline and Runtime tabs show why](docs/assets/readme/hero.gif)

*"I searched for Oslo and the list shows seven cities": the older answer landed last. Both takes, in Android Studio and with an agent, are [on the site](https://yamsergey.github.io/dta/#see).*

## Four ways in

| | | |
|---|---|---|
| **Android Studio** | A tool window beside your code; nothing to change in the project | [Plugin](#android-studio-plugin) |
| **Terminal** | `dta run`, then ask: plain text, or `--json` for scripts and CI | [CLI](#command-line) |
| **Your agent** | An MCP server: the agent looks, changes the conditions and checks its fix | [Agents](#connect-your-ai-agent) |
| **On the phone** | The sidecar: Network, Data, ViewModels and Layout on the device, no computer | [Sidecar](#on-the-phone) |

**Try it in a minute:** the demo app has DTA and the sidecar built in. Install `dta-demo-<version>.apk` from the [latest release](https://github.com/yamsergey/dta/releases/latest) on an Android phone and open "Markets · DTA" (prices come from Kraken's public API; it is a debug build, so Android asks you to allow the install).

## What it shows

- **Layout**: the merged View and Compose tree of every window, beside the screen it was captured from; Compose call sites and parameters; detail levels from semantics to the full composition.
- **Network**: HTTP and WebSocket in one live list (OkHttp 3–5, `HttpURLConnection`, three WebSocket libraries), whole bodies, the call site of every request, search and saved filters, history across app restarts. Protobuf bodies read as JSON from your `.proto` files; OpenTelemetry exports decode out of the box.
- **Scripts**: one JavaScript script per app delays, rewrites, mocks, drops or throttles traffic, and pushes WebSocket messages to the app. Every touched entry says so.
- **Data**: shared preferences, databases, DataStore (protobuf included) and files, read and changed in place.
- **Runtime**: activities, navigation, ViewModels, functions you can invoke, live objects on the heap, threads and the dependency-injection graph (Hilt, Koin and others).
- **Timeline**: clicks, windows, toasts, requests, navigation and the app's own events on one time axis, with their causes. Off by default: turn it on in the Timeline tab, or `dta timeline enabled on`.
- **Links**: deep links and App Links that reach the app, and how each one resolves.
- **Browser** (off by default): the app's WebView pages and the Custom Tabs it opens.

![Network tab: four searches, the scripted ?q=o answer, and the Initiator down to PlacesViewModel.search](docs/assets/readme/network.png)

*Network with the code that sent each request.*

Where you see it:

| | Android Studio | Terminal | Agent | Phone |
|---|:-:|:-:|:-:|:-:|
| Layout | ● | ● | ● | ● |
| Network | ● | ● | ● | ● |
| Scripts | ● | ● | ● | ready-made rules |
| Data | ● | ● | ● | no files |
| Runtime | ● | ● | ● | ViewModels |
| Timeline | ● | ● | ● | – |
| Links | ● | ● | ● | – |
| Browser | ● | ● | ● | – |

## Quick start

### Android Studio plugin

Install **DTA - Development Tools for Android** from Settings › Plugins › Marketplace ([page](https://plugins.jetbrains.com/plugin/31236-dta---development-tools-for-android)). Android Studio 2025.2.1 or newer.

Run your app's debug build from Android Studio as usual. The plugin adds DTA to debuggable builds through a Gradle init script; no project file changes. The DTA tool window opens at the bottom. The plugin carries its own daemon, so you need nothing else.

### Command line

```bash
brew install yamsergey/packages/dta-cli      # Java 21 or newer, adb on PATH or ANDROID_HOME
cd path/to/your/android/project
dta run                                      # build the debug variant with DTA, install, launch, wait for "DTA connected"
dta layout --text Pay                        # the screen tree, filtered
dta network list --status 4xx                # captured traffic
dta network watch                            # follow it live
```

`dta --help` lists every command; `--json` prints the full result for scripts.

### Connect your AI agent

- **With Android Studio**: open the Agents tab, turn the server on, and copy the configuration for Claude Code, Cursor, Gemini in Android Studio, Claude Desktop or VS Code. The server listens on loopback only, with a credential kept in the IDE's password safe.
- **Claude Code without the IDE**: `/plugin marketplace add yamsergey/dta`, then `/plugin install dta@dta`. It needs the `dta` command on `PATH`.
- **Any other MCP client**: run `dta mcp` as a stdio server.

Answers to agents are bounded and say what they left out and how to get it.

### On the phone

![The sidecar on a phone: the Network list, a body as a graph, a rule that makes the next request answer 503, the app's preferences, and the screen with its tree](docs/assets/readme/sidecar.png)

The sidecar is a second launcher icon next to your debug app: the live Network list with the same search as the plugin, bodies as JSON tree or graph, ready-made rules (delay, slow network, an error status, a dropped connection, offline) that make the next request misbehave, the app's databases, preferences and DataStore, its ViewModels, and the screen with its View and Compose tree. It runs in its own process and asks for no permission; while one of its screens is open it keeps the app from being frozen, and lets go when you leave.

- **Android Studio**: Settings › Tools › DTA › *Also add the on-device screen (sidecar)*.
- **Terminal**: `dta run --sidecar`.
- **Build file**: `debugImplementation("io.github.yamsergey:dta-sidecar:1.0.3")` next to the sidekick.

The icon is called "DTA"; set the string `dta_sidecar_launcher_label` in your debug resources to name it, for example "Markets · DTA". Timeline, the heap and your own scripts stay on the computer.

### Add DTA to the build yourself (optional)

`dta run` and the plugin inject DTA for you. To declare it in the project instead:

```kotlin
dependencies {
    debugImplementation("io.github.yamsergey:dta-sidekick:1.0.3")
}
```

It starts itself through AndroidX Startup. It is never added to release builds; `dta-state-noop` gives the `dta-state` API with empty bodies for them.

## Privacy

- **Network history** is kept by default only while DTA runs: on this computer it is encrypted with a key held in DTA's memory and is unreadable once DTA stops. **Keep on disk** (the Network tab or Settings › Tools › DTA) keeps it across restarts, as it was sent, readable by your user only.
- **Secrets are masked for agents** by default: credential headers, tokens, cookies and known secret fields read as `[redacted len=N #fingerprint]`, and equal fingerprints are equal values. Only the plugin's settings change this. The plugin's own views show real values.
- DTA listens on loopback only and needs an owner-only token. Everything it keeps is under `~/.dta` (`DTA_HOME`); deleting that folder deletes it all.

## Requirements

- Java 21 or newer (the plugin uses Android Studio's own).
- adb, found through `DTA_ADB`, `ANDROID_HOME`, `ANDROID_SDK_ROOT` or `PATH`.
- A debuggable build. Network capture needs Android 9 (API 28) or newer; on older versions DTA says what it cannot see. The sidecar runs on Android 7 (API 24) and newer.

## More

- [Reference](docs/reference.md): every feature in detail, the CLI, the daemon, the modules.
- [Release notes](docs/release-notes/); coming from 0.9: [upgrading](docs/release-notes/1.0.0.md#upgrading-from-09).
- [Claude Code plugin](plugins/dta/README.md).
- Issues and questions: [GitHub issues](https://github.com/yamsergey/dta/issues).

## Build & test

```bash
./gradlew build                 # everything, the sidekick AAR included
./gradlew check                 # the deviceless suite
```

End-to-end checks (a harness driving an emulator with fixture apps) are kept outside this repository.

## License and third-party code

DTA is licensed under the [Apache License 2.0](LICENSE).

`dta-sidekick/src/main/cpp/third_party/slicer` is AOSP dexter/slicer (Apache 2.0), vendored with one patch (checks throw instead of aborting); see its `README.dta`. `dta-sidekick-rhino` repackages Mozilla Rhino (MPL 2.0, license kept as `META-INF/rhino-LICENSE.txt`). The control entry hook (`cpp/control_entry_hook.cc`) follows Android Studio's `ArrayParamsEntryHook` (Apache 2.0). The daemon uses protobuf-java (BSD-3-Clause), the OpenTelemetry protocol descriptors `opentelemetry-proto` (Apache 2.0) and Square Wire's `.proto` parser `wire-schema` (Apache 2.0); none of them ship in the app.
