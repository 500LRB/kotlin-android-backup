# Foundation architecture

| Gradle module | Responsibility |
| --- | --- |
| `foundation` | The `core` package defines device modes, transport sessions, inspection results and directional capabilities. The `adb` package discovers ADB, runs bounded host processes and parses inventory. The `device` package implements read-only initialization and wireless actions. |
| `desktop-app` | Composes adapters in `Main.kt`, persists preferences, owns the observable workspace and renders the Material 3 shell. Screens receive immutable state, dispatch typed actions and invoke OS UI for file selection and clipboard copying. |

The build pins Kotlin 2.2.20, Compose Multiplatform 1.9.1, Material 3 1.9.0, coroutines 1.8.1 and JUnit 4.13.2. The core runs without Compose or the Android SDK. The project defers SQLite indexing and Kotlinx Serialization manifests until backup data exists.

## Control flow

`Workspace` exposes a read-only `StateFlow<ScreenState>`. The window owns its coroutine scope. Its monitor validates the executable and polls `adb devices -l` every four seconds after the previous refresh completes. Manual refresh wakes the same monitor. Navigation preserves selection and active work. A new executable cancels operations from the previous configuration.

A selectable session requires an authorized row with a unique serial and positive transport ID. The bridge checks the current roster and reads the serial from that transport before probing. Every device command uses `-t` with the selected transport ID. Inspection revalidates identity and current user before publishing results. The optional root-manager check repeats both checks before asking for approval. Observed absence, ambiguity, lost authorization, a replaced transport or a failed roster refresh invalidates the selection and any active inspection.

The runner uses argument vectors, drains both pipes concurrently, limits each captured stream to 512 KiB and allows four concurrent clients. Commands have individual timeouts. Cancellation terminates the client. The current inspection is read-only and transient. Jobs that transfer data will need durable journals.

## Persistence and extension points

Preferences use a temporary sibling file followed by replacement, with an atomic move where the filesystem supports it. Linux uses `$XDG_CONFIG_HOME/android-backup` or `~/.config/android-backup`. Windows uses `%APPDATA%\android-backup`. A manually staged `platform-tools` subdirectory is included in discovery. An explicit custom path takes precedence and produces its own validation error if invalid.

Tests inject `CommandRunner`, executable checks, platform locations, device bridges and preference writers. Separate access method, availability and reason accompany each backup and restore capability. Milestone 2 can build plans and providers on these boundaries. The current APK, private-data and contacts entries describe unavailable providers.
