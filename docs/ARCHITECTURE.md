# Foundation architecture

| Gradle module | Responsibility |
| --- | --- |
| `foundation` | The `core` package defines device modes, transport sessions, inspection results and directional capabilities. The `adb` package discovers ADB, runs bounded host processes and parses inventory. The `device` package implements read-only initialization and wireless actions. |
| `desktop-app` | Composes adapters in `Main.kt`, persists preferences, owns the observable workspace and renders the Material 3 shell. Screens receive immutable state, dispatch typed actions and invoke OS UI for file selection and clipboard copying. |

The build pins Kotlin 2.2.20, Compose Multiplatform 1.9.1, Material 3 1.9.0, coroutines 1.8.1 and JUnit 4.13.2. The core runs without Compose or the Android SDK. Kotlinx Serialization writes the portable JSON manifest. SQLite indexing remains planned for the library.

## Control flow

`Workspace` exposes a read-only `StateFlow<ScreenState>`. The window owns its coroutine scope. Its monitor validates the executable and polls `adb devices -l` every four seconds after the previous refresh completes. Manual refresh wakes the same monitor. Navigation preserves selection and active work. A new executable cancels operations from the previous configuration.

A selectable session requires an authorized row with a unique serial and positive transport ID. The bridge checks the current roster and reads the serial from that transport before probing. Every device command uses `-t` with the selected transport ID. Inspection revalidates identity and current user before publishing results. The optional root-manager check repeats both checks before asking for approval. Observed absence, ambiguity, lost authorization, a replaced transport or a failed roster refresh invalidates the selection and any active inspection.

The runner uses argument vectors, drains both pipes concurrently, limits each captured stream to 512 KiB and allows four concurrent clients. Commands have individual timeouts. Cancellation terminates the client. The current inspection is read-only and transient. Binary transfers stream into temporary files, cap output at the reviewed size and report byte counts.

## Persistence and extension points

Preferences use a temporary sibling file followed by replacement, with an atomic move where the filesystem supports it. Linux uses `$XDG_CONFIG_HOME/android-backup` or `~/.config/android-backup`. Windows uses `%APPDATA%\android-backup`. A manually staged `platform-tools` subdirectory is included in discovery. An explicit custom path takes precedence and produces its own validation error if invalid.

Tests inject `CommandRunner`, executable checks, platform locations, device bridges and preference writers. Separate access method, availability and reason accompany each backup and restore capability. APK eligibility is evaluated against the selected package during review. Contacts and private data providers remain pending.

## Backup flow

The backup section shares the desktop shell and is scoped to an inspected transport and user. BackupSource obtains package and public-file inventories and validates the session. BackupWorkflow expands selections, collapses overlapping folders and builds a read-only plan. Confirmation passes the plan to DirectoryBackup with injected copy and revalidation functions. Its journal, verifier and atomic commit operate on the destination filesystem. Transfer and verification events feed the persistent bottom bar. Sidebar navigation preserves the workflow. Losing the inspected session cancels its scope. [Directory format](BACKUP_FORMAT.md)

The selector and review load labels and supported raster icons lazily. The inspected session keeps a bounded preview cache keyed by package, version, base file path, size and modification time. Previews use a temporary base APK copy of up to 16 MiB and remove it after reading. The preview cache is separate from planning, transfer and verification. Missing or unsupported artwork uses a themed APK badge.

## Directory restore

The desktop restore wizard retains the selection, reviewed decisions and results in the inspected session. The foundation importer checks version 1 snapshots and emits package, file and directory items. RestoreEngine uses the existing transport-bound BackupSource to validate the target profile and inspect installed APKs. Review reads the target without writing. After confirmation, execution freezes the selected payload bytes in temporary storage, revalidates target state, installs APKs before shared files, and reads back the results. Cancellation and retries return through review.

## Execution presentation

The two engines emit structured item milestones alongside their existing overall progress callbacks. The desktop reduces these milestones into per-item and per-component state and a bounded diagnostic log. Queued labels describe the reviewed selection. Verified labels come from a published backup or verified target readback. Backup component status separately records verified staging and reuse. The queue and log are local to the current execution and retain their results through the results screen.
