# Foundation architecture

| Gradle module | Responsibility |
| --- | --- |
| `foundation` | The `core` package defines device modes, transport sessions, inspection results and directional capabilities. The `adb` package discovers ADB, runs bounded host processes and parses inventory. The `device` package implements read-only initialization and wireless actions. |
| `desktop-app` | Composes adapters in `Main.kt`, persists preferences, owns the observable workspace and renders the Material 3 shell. Screens receive immutable state, dispatch typed actions and invoke OS UI for file selection and clipboard copying. |

The Gradle version catalog is the source of truth for dependency and plugin versions. The core runs without Compose or the Android SDK. Kotlinx Serialization writes the portable JSON manifest. SQLite indexing remains planned for the library. [Gradle version catalog](../gradle/libs.versions.toml)

## Control flow

`Workspace` exposes a read-only `StateFlow<ScreenState>`. The window owns its coroutine scope. Its monitor validates the executable and polls `adb devices -l` every four seconds after the previous refresh completes. Manual refresh wakes the same monitor. Navigation preserves selection and active work. A new executable cancels operations from the previous configuration.

A selectable session requires an authorized row with a unique serial and positive transport ID. The bridge checks the current roster and reads the serial from that transport before probing. Every device command uses `-t` with the selected transport ID. Inspection revalidates identity and current user before publishing results. The optional root-manager check repeats both checks before asking for approval. Observed absence, ambiguity, lost authorization, a replaced transport or a failed roster refresh invalidates the selection and any active inspection.

The runner uses argument vectors, drains both pipes concurrently and allows four concurrent clients. Captured streams default to 512 KiB. Folder listings use a higher, bounded stdout budget and strict UTF-8 decoding. Commands have individual timeouts. Cancellation terminates the client. Inspection is read-only on the device. Authorization remains session-scoped. Binary transfers stream into temporary files, cap output at the reviewed size and report byte counts.

## Persistence and extension points

Preferences use a temporary sibling file followed by replacement, with an atomic move where the filesystem supports it. Linux uses `$XDG_CONFIG_HOME/android-backup` or `~/.config/android-backup`. Windows uses `%APPDATA%\android-backup`. A manually staged `platform-tools` subdirectory is included in discovery. An explicit custom path takes precedence and produces its own validation error if invalid.

Tests inject `CommandRunner`, executable checks, platform locations, device bridges and preference writers. Separate access method, availability and reason accompany each backup and restore capability. APK eligibility is evaluated against the selected package during review. Contacts and private data providers remain pending.

## Backup flow

The backup section shares the desktop shell and is scoped to an inspected transport and user. BackupSource obtains package and public-file inventories and validates the session. BackupWorkflow expands selections, collapses overlapping folders and builds a read-only plan. Confirmation passes the plan to DirectoryBackup with injected copy and revalidation functions. Its journal, verifier and atomic commit operate on the destination filesystem. Transfer and verification events feed the persistent bottom bar. Sidebar navigation preserves the workflow. Losing the inspected session cancels its scope. [Directory format](BACKUP_FORMAT.md)

For multiple files on the standard ADB path, bounded shell batches check canonical paths and sizes and collect SHA-256 for small files. Each batch is scoped to the selected transport. Transfers retain the device and profile checks. Legacy compatibility falls back to individual queries.

The selector refreshes inventory, versions and sizes without downloading APKs. It looks up previously cached apps even off screen. Only selected apps can request a temporary base APK for presentation, capped at 16 MiB. Review and snapshot creation check the cached base digest against the reviewed APK hash. Missing previews can be collected from the verified local base APK up to 128 MiB, with the same manifest, resource and image limits. Unsupported resources retain generic fallbacks.

`ApkPreviews` shares results between selection, review, the optional local profile and the snapshot writer. Profile records in the configuration directory’s `profiles` subdirectory are atomically replaceable, disposable files. The session key includes package, category, version, paths, sizes and timestamps. Shared hints require a saved profile and version, and use the package ID, version, host and reported device locale, component filenames and sizes. Timestamps and installation directories may differ between devices. Selection compares a fresh device digest before accepting a shared hint. A matching old profile record migrates on lookup. The importer has no dependency on these records.

## Directory restore

The desktop restore wizard retains the selection, staging location, reviewed decisions and results in the inspected session. The foundation importer checks version 1 snapshots and emits package, file and directory items. RestoreEngine uses the transport-bound BackupSource to validate the target profile and inspect installed APKs. Review reads the target without writing. After confirmation, the engine checks local staging space, freezes the selected payload bytes and validates each staged APK set once. Preflight and pre-write assessments reuse that result and read the target state again. Installed APK signer results can be reused when a fresh device SHA-256 matches the exact verified bytes. The engine installs APKs before shared files and reads back the results. Cancellation and retries return through review.

## Execution presentation

The two engines emit structured item milestones alongside their existing overall progress callbacks. The desktop reduces these milestones into per-item and per-component state and a bounded diagnostic log. Queued labels describe the reviewed selection. Verified labels come from a published backup or verified target readback. Backup component status separately records verified staging and reuse. The queue and log are local to the current execution and retain their results through the results screen.

## Recovery and result export

A directory scan reads bounded journal summaries only on request. The backup workflow reconstructs the selection and compares the freshly inspected plan with the original staging key. Confirmation still goes through the ordinary locked writer and its verified-reuse path. The execution queue maps final states to typed report rows, leaving identifiers and raw diagnostic text outside the exporter.
