# Implementation status

## 2026-12-15 · CI verification

Pull-request builds retain per-platform test reports and add a separate disposable API 22 AVD check for `LegacyAvdTest`, including an explicit check that JUnit did not skip the test. The main-branch packaging workflow now tests the actual merged code on each target before packaging. Hosted execution of the new configuration must pass before considering CI emulator coverage validated; physical devices and modern Android hardware remain untested. Branch protection is a repository setting, not enforced by this workflow.

## 2026-12-14 · Device validation (#32, partial)

The opt-in API 22 emulator test exercised inspection, directory backup, import and a Keep both restore over local ADB on Debian 13. Independent pulls confirmed both files. APK restore was blocked at signature verification. See [validation records and reproduction steps](COMPATIBILITY.md#android-validation-records-32). No designated phone or authorized hardware results were available. The real-device checklist item remains open.

## 2026-12-14 · Experimental legacy operations (#29)

Older builds can report the active user through the accessibility service, expose a single-owner primary mount and use toolbox commands for file enumeration, sizes and no-overwrite moves. Restore can verify staged and final content with independent host SHA-256 readback. Scoped package queries can recover a confirmed single APK. Installation checks the specific command for profile support. See [legacy limits](COMPATIBILITY.md#experimental-legacy-android). Hardware validation remains outstanding.

## 2026-12-14 · Removable transfers (#35)

The sequential copier queries mounted volumes only on the first removable file in each session validation window (32 files or two seconds). Each path must belong to that set. A failed transfer or validation discards the window. The per-selection mount checks, full source recheck, active-user and opened-file checks still apply. A mount change can take until the next window to be observed. Legacy and standalone copies still check each time.

A fixed-clock fixture transferring 320 removable files measured 320 mount queries before and 10 after, reducing total host commands from 670 to 360. This measures command counts only. The 30 backup source, public storage and directory writer tests passed on Linux. Physical SD card performance remains unmeasured.

## 2026-12-13 · Directory backup and connectivity

**#28** Optional preview failures now produce warnings. Older thumbnail hashes are ignored. Payload SHA-256, bounded PNG decoding and publication checks remain mandatory.

**#29** Experimental directory operations now use explicit profile checks, legacy size and storage fallbacks, independent SHA-256 readback and per-item restore checks. Hardware testing remains open.

**#30** Shared presentation metadata is bounded and independently removable. Profile IDs never determine backup identity. Cross-profile tests check transfer counts, version and locale changes, migration, restart and snapshot hashes.

**#31** Modern sequential backup revalidates the roster, serial and user every 32 files or two seconds, whichever comes first. Each pinned stream checks the active user and the opened regular file, with a completion trailer. Experimental legacy transfers retain separate validation. Different mount aliases can fail closed.

For 320 transfers with a fixed clock, the runner fixture counted 350 host ADB calls versus 1,280 before batching (72.7% fewer). This excludes planning and source rechecks. A Linux process simulation using 4 KiB files, three /bin/true stand-ins for session checks and a stub current-user command gave noisy medians of 12.21 s before and 10.33 s after over three runs alongside the build. This does not measure phone throughput or predict a hardware speedup.

**#32** Managed ADB installation, saved connection addresses and consent-based USB-assisted TCP/IP are implemented. The two official archives passed checksum and extraction checks. See [compatibility evidence](COMPATIBILITY.md) for hardware gaps.

**#33** Backup exclusions apply to selection, recursive enumeration and rechecks. Removable storage requires a confirmed profile mount. Fixture tests cover exclusions, unmounted and wrong-user volumes and portable destination mapping. The recovery browser checks a fresh plan before retry and the result screens can export sanitized JSON and plain text.

## 2026-12-12 · Portable app previews and device profiles (#25 and #26)

**#25** adds optional version 1 application labels and checked PNG thumbnails. Restore prefers the saved preview. Tests move the snapshot, remove the profile, verify that the APK parser is bypassed, exercise legacy fallback and reject unsafe, damaged and oversized metadata. Preview failures during extraction leave the APK backup available. Referenced thumbnails must pass integrity checks. [Snapshot format](BACKUP_FORMAT.md#portable-app-previews)

**#26** adds last-known device summaries and on-demand previews under Settings → Saved device profiles. The selector can refresh metadata for unselected apps without fetching APKs. Tests cover restart, disconnection, removal, transport changes, distinct users and devices, source changes, preview transfer counts and reuse of a verified local APK larger than 16 MiB. A valid shell-visible Android ID and confirmed user are required for persistence. [Profile handling](SECURITY.md#local-device-profiles)

All 71 tests passed on Linux with JDK 21, including 54 foundation and 17 desktop tests. No tests were skipped. These runs used ADB fixtures and temporary host files. Hardware, OEM Android ID behavior and Windows remain unverified.

## 2026-12-12 · Directory backup durability (#24)

Directory publication now forces verified payloads, manifests and recovery journals and synchronizes directory changes on Linux. The writer reports a warning on Windows and preserves the snapshot and recovery files if completion fails after publication. [Guarantees and limitations](BACKUP_FORMAT.md#host-power-loss)

All 50 foundation tests passed on Linux. Injected failures cover fresh and reused payloads, copy fallback, journal, manifest and directory barriers. Physical power loss, Windows and remote or removable storage were not exercised.

## 2026-12-06 · Directory backup and restore maintenance

The desktop settings offer larger bounded listings and manifests, and a fast final metadata recheck for eligible shared files. Backup keeps an atomic staging checkpoint per verified payload, probes hard-link support and budgets fallback copies. Restore reports the local staging requirement, accepts an alternate staging directory, and attempts to preserve and verify personal-file modification times. APK compatibility reuses staged APK results and signer checks tied to freshly read device hashes.

`./gradlew --offline clean build` passed all 58 Linux tests, with 46 foundation tests and 12 desktop tests. Regression fixtures cover large listings and manifest import, omitted unsafe names, fast-mode integrity, cancellation and restart, copy fallback, insufficient staging space, old timestamps and changed restore targets. Physical devices, Windows execution and real network or removable filesystems were unavailable for this run. Android timestamp support and transfer speed were tested with fixtures only.

A Linux benchmark using the production writer, 3,000 synthetic empty files and three runs after a 100-file warm-up measured a median of 4.36 seconds on `c1e6544` and 0.75 seconds with the changes. JVM bytes passed to write calls fell from 1,108,529,598 to 602,848, including manifest and journal writes. A signed two-APK replacement fixture recorded 96 versus 64 ADB commands and three versus one transfers of the installed base APK. Both runs read eight installed payload hashes across review, execution and readback. These measurements use synthetic files and a simulated ADB target.

## 2026-12-02 · Live execution queues

Backup and Restore share an execution queue with item status, expandable components, optional following of the active item and an expandable diagnostic log. Backup shows transfer progress, snapshot verification, staged-file reuse and signing warnings from the engine. Restore shows staging, installation or file transfer, and target verification using the same queue. Both keep the persistent progress and cancellation controls. The current run’s item results and log stay in the workflow after completion, failure or user cancellation, until the user leaves the results or starts a fresh review.

The log records phase changes, warnings and errors with local timestamps. It retains the latest 400 entries to bound memory. The operation queue uses the existing APK presentation cache and falls back to package IDs and a generic icon when artwork is unavailable. Backup marks an item verified after snapshot commit. Restore marks an item verified after target readback. A cancelled backup can show verified staged components before a later run publishes the snapshot. All 49 Linux tests passed. The tests cover cancellation and reuse events, integrity failures, APK rows, auto-follow, and diagnostic retention. Physical-device and Windows execution remain unverified.

## 2026-12-01 · Restore selection and device setup

Restore shares Backup’s category headers, selection controls and APK presentation. Imported items retain their manifest category and version. Expand categories to select individual items, use category checkboxes, filter by name or path and sort by name, identifier, size or version. Reviews show the existing compatibility results and conflict decisions. The folder selection, APK fallback artwork and existing verification rules apply to version 1 snapshots.

Validated ADB opens Connected devices directly. Successful inspection completes setup, shows Device ready when the profile is verified and returns to Backup or Restore when setup began there. Settings persists Experimental legacy Android support, off by default. It adds fallbacks for explicit current-user reports, CPU ABI properties and canonical paths on known Android 6.0 or earlier devices. Versions before 6.0 support experimental inspection only. Directory operations still require device authorization, a verified profile, scoped provider commands and full integrity checks. Older physical devices remain untested. All 48 Linux tests passed. Compose fixtures cover category selection, snapshot app metadata and the device-ready status bar. Simulated ADB tests cover version gates and ambiguous or changed legacy profiles.

## 2026-12-01 · Device reboot controls

Overview offers confirmed reboot requests for the selected, inspected device. Download mode requires a Samsung manufacturer report. Bootloader/Fastboot is offered for identified non-Samsung devices. Fastbootd additionally requires Android 10 or newer and reported dynamic partitions. These properties are compatibility signals. The device firmware determines whether the requested mode is entered. Reboot controls are disabled during device setup, wireless operations, backup and restore. ADB rechecks the selected transport before sending the request.

## 2026-12-01 · Milestone 3 directory restore

Restore is available from Overview and the sidebar. It binds to the inspected Android transport and user, validates all version 1 directory payloads, and offers granular selection followed by a read-only compatibility and conflict review. APKs are installed as complete signed sets. Public files are staged beside their target and checked before and after publication. Results report installed APK byte hashes or file-content verification. Root and companion access are unnecessary for this workflow.

The Linux build passed all 41 tests with zero skipped using `./gradlew --offline build test --rerun-tasks`. The round-trip tests create directory backups with the production writer and restore them to a simulated target profile. Coverage includes a signed base and feature split, keep-both file conflicts, empty directories, corrupt objects, invalid references, incompatible SDK, target changes and an end-to-end Compose confirmation flow. Physical-device and Windows restore execution remain unverified. Progress shows phases and counts during ADB commands and measured bytes while staging locally. After interruption, a fresh review reconciles target contents. Durable restore journaling, the backup library, operation history and standalone installer remain open.

## 2026-11-30 · Dependency and packaging maintenance

Gradle 9.9.3, Kotlin 2.4.21, Compose 1.12.2 and the updated dependency set passed 35 tests on Linux with Temurin 21. The amd64 DEB and Linux x64 executable fat JAR both opened their windows on a virtual display. The Windows x64 dependency variant resolved, with MSI creation and Windows tests pending the first hosted CI run with this workflow. [Dependency audit](DEPENDENCY_AUDIT.md) · [Packaging instructions](../README.md#package-and-download)

## 2026-11-30 · Milestone 2 directory backups

Implemented selection, review, transfer, verification and results for split APKs and public files. The selector groups user and system APKs and public folders into expandable sections. Each implemented section retains its selections and reports the selected count and estimated size, with a mixed state for partial selection. Search uses package IDs, paths and loaded app names. Sort by name, identifier, size or version. Rows show a separate disabled App data checkbox with its access requirement. Other Section 8.1 categories show their current requirements and availability without entering the backup plan. Snapshots include a portable manifest and signer fingerprints where available. The destination journal supports verified reuse after interruption. [Format and guarantees](BACKUP_FORMAT.md)

The backup and device setup wizards share a graphical step indicator in the persistent status bar. Finishing setup restores the regular device and ADB status. New backup and disabled Restore sit below Device information in the sidebar and remain available as actions on Overview. Overview summarizes root, companion and provider checks. Device information retains detailed diagnostics. Review shows labels, raster icons when available, versions, sizes and expandable split names. Transfer and verification report progress in the shell, including while viewing Overview.

The Linux build passed 36 tests. Compose coverage includes the return to normal status after setup, an unavailable category, indeterminate and bulk selection, selection across collapse and expansion, name search and reuse of a cached APK preview in review. A UI test selected a synthetic split package, reviewed it without destination writes, confirmed it and inspected the published snapshot. The unsigned fixture supplied a real application label and icon and produced the expected signature warning. The test also left the wizard during review and transfer. A second Compose test backed up a public folder, checked the published file bytes and verified the manifest retained its empty subdirectory. Other tests exercised bounded binary transfer, quoted paths, profile changes, missing splits, empty folders, source changes, corruption, cancellation and retry.

App metadata loads as app rows are shown. Load app details also loads remaining previews for expanded app categories so names can be searched and sorted. The preview cache reuses artwork and labels for eligible base APKs up to 16 MiB when version and file metadata match. Larger APKs and unreadable or unsupported resources use package IDs and generic icons. Preview files are temporary and never substitute for source validation, hashes or snapshot verification. User-defined exclusion patterns, removable storage and a dedicated recovery browser remain open. The next hardware checks are a signed split APK set and a large public file on a designated Android device, followed by disconnect and retry. Windows runtime remains unverified.

## 2026-11-29 · Milestone 1 session record

The first working path runs from ADB discovery through selecting an authorized device, inspecting it and copying its metadata. The repository began with the specification and engineering guide. Two Gradle modules now separate the desktop UI from the ADB and device logic.

### Delivered

| Area | Behavior |
| --- | --- |
| Build | Gradle 8.14.3 wrapper with distribution checksum, pinned catalog, Kotlin/JVM 21 and Compose Material 3. Both modules compile and have JVM tests. |
| Desktop | Overview, settings, device list, wireless debugging and device information. System/light/dark themes, persistent preferences and a three-step bottom status bar. Navigation preserves active inspection. |
| ADB setup | Automatic search, explicit custom executable, version validation, diagnostics and a link to Google’s official tools. |
| Selection | Periodic and manual refresh, authorization guidance, mode recognition and rejection of ambiguous targets. Observed connection loss clears the report and requires reselection. |
| Wireless | Manual modern pairing through stdin, connection using the separate port and on-demand mDNS service listing. |
| Inspection | Cancellable, transport-bound checks for Android and build properties, profile IDs, package count, RAM, storage, battery, ADB features and existing root. Unknown fields remain visible. The copyable report omits the connection ID. |
| Access reporting | Separate backup and restore capability results, method labels, denial and unknown states. Root-manager consent applies to one inspection. Unsupported non-root fallbacks give an explicit reason. |

### Verification

| Check | Observed result |
| --- | --- |
| `./gradlew tasks --all` | Discovered desktop build, run, test and distribution tasks. |
| `./gradlew --offline build test --rerun-tasks` | Passed on Debian 13 x86-64 with the warmed dependency cache. 19 foundation tests and 4 desktop tests, zero failures and zero skipped. |
| Process integration tests | Real child JVMs exercised argument boundaries, exit status, simultaneous stdout/stderr, output limits, timeout and cancellation. |
| ADB and controller fixtures | Covered discovery, incompatible executables, connection modes, ambiguous transports, target changes, current-user changes, root consent/denial/timeout, fallback reasons, wireless output parsing and preference persistence. |
| `adb version` and `adb devices -l` | Real Platform Tools 37.0.3 reported ADB 1.0.41. The server started with a writable key directory and returned an empty roster. |
| Graphical smoke test | Launched the real desktop app under X11, validated ADB, navigated setup, switched to dark theme and checked the empty roster and wireless screens. A native rendering crash with the host’s default webfont was encountered during development. The exercised screens passed after bundling Roboto and removing two glyphs that forced system font fallback. |
| Packaged app with a synthetic ADB executable | Displayed an unauthorized device beside an authorized device. Selected the authorized target, inspected it, read back the copied report without its connection ID, then removed the target from the fixture. The UI cleared the selection and returned to device selection with inspection disabled. |
| `:desktop-app:createDistributable` and `:desktop-app:packageDistributionForCurrentOS` | Built and launched the Linux application image. Built the amd64 DEB using Debian’s fakeroot tools staged in a temporary directory and checked its control metadata with `dpkg-deb --info`. System installation and upgrade were untested. |

The screenshot shows the packaged Linux app inspecting synthetic data during the graphical test.

![Device inspection of the synthetic test device](images/fixture-inspection.png)

### Partial, planned and untested

- **Hardware validation** awaits an explicitly designated test phone or emulator. USB authorization, multi-device isolation, Android 11+ pairing, root-manager dialogs, profile handling and OEM response differences have fixture coverage only.
- **ADB setup** supports manual installation. In-app download, checksum verification and extraction are pending.
- **Wireless** still needs legacy consent-based USB-assisted TCP/IP setup and saved connection endpoints.
- **Capabilities** cover the read-only report and explicit reasons for unavailable providers. Companion presence, private app data, APK transfers and actual backup or restore execution are pending.
- **Desktop polish** still includes reduced-motion preferences, broader keyboard/accessibility checks, unusual font fallback coverage and detailed diagnostic export.
- **Platform coverage** includes a configured Linux/Windows CI matrix. Windows execution, MSI packaging, other Linux distributions and physical-device compatibility remain unverified.
- **Milestones 2–6** remain planned. Durable backup journals, SQLite indexing, serialized manifests, restore workflows, archive storage and the Android companion will be introduced with their corresponding providers.

### Next steps

1. Exercise Milestone 1 on designated USB and Android 11+ wireless devices. Capture sanitized fixtures for authorization changes, reconnects and existing root-manager responses.
2. Finish managed Platform Tools installation, remaining connection paths and host validation.
3. Begin Milestone 2 with selected-profile package inventory, base/split discovery and a verified directory backup of a selected APK set. Define and test the first manifest alongside that writer.
