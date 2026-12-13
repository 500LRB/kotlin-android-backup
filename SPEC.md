# Android Backup and Restoration Utility — Product and Technical Specification

**Status:** Proposed specification · **Project name:** TBD · **License:** Apache-2.0

This document is the source of truth for product behavior and acceptance criteria. `AGENTS.MD` defines the implementation workflow and engineering rules. The project name is intentionally undecided; centralize application branding, package identifiers and display strings so they can be changed without rewriting the application.

## 1. Product objective

Build a functional, local-first desktop application for backing up, restoring, migrating and managing Android devices through Android Debug Bridge (ADB). It should make supported Android backup operations accessible without manual terminal commands and show exactly what can and cannot be backed up on a particular device.

Support rooted and non-rooted devices, Android 6.0 (API 23) through the latest stable Android release, and Windows and Linux desktops. Compatibility is a target, not a promise that every device supports every operation. Adapt to Android version, OEM behavior, device mode, user/profile, permissions, root availability and available backup providers.

The final product must support granular backups, both directory and portable archive formats, optional encryption, a backup library with history and incremental snapshots, and an optional Android companion. Deliver a working MVP first and expand in milestones. Do not claim later-milestone functionality is implemented prematurely.

### Non-goals

- Rooting devices, unlocking bootloaders, bypassing ADB authorization or device-management policies, weakening SELinux or circumventing Android permissions.
- Firmware flashing, system partition imaging, extracting protected credentials or encryption keys, or promising a complete clone of an Android device.
- Mandatory accounts, cloud services, ads, subscriptions or analytics.
- Native SMB/SFTP clients in the MVP; mounted network shares are ordinary filesystem destinations.
- macOS support in the initial scope.

## 2. Technology and architecture

- Kotlin/JVM for the desktop; Compose Multiplatform for Desktop; desktop-oriented Material 3.
- Gradle Kotlin DSL, Gradle wrapper and a pinned dependency version catalog. Select stable, mutually compatible versions at implementation time; document the selected JDK/toolchain.
- Kotlin coroutines, Flow and StateFlow for observable asynchronous operations and unidirectional state flow.
- Kotlinx Serialization for versioned manifests and structured data; SQLite for the local index, backup library and history.
- Android Platform Tools for ADB; an optional native Kotlin Android companion with minSdk 23 and current supported target SDK.
- JUnit and appropriate Kotlin test libraries; injectable mock ADB and filesystem boundaries for tests.
- Target Windows 10/11 and common Linux distributions (including Arch, Debian, Ubuntu and Fedora). Document actual tested combinations and supported architectures. Provide native packages or portable distributions where practical.
- Original code licensed under Apache-2.0; respect licenses and distribution terms of dependencies and Platform Tools.

Suggested logical modules (combine small modules initially when simpler, while preserving interfaces):

| Module | Responsibility |
| --- | --- |
| `desktop-app` | Entry point, lifecycle and dependency composition |
| `ui` | Compose screens, navigation, state presentation and reusable components |
| `core` | Domain models, contracts, shared errors and utilities |
| `adb` | Executable discovery, process management, device discovery and transport |
| `device` | Authorization, metadata, profiles, root and capability evaluation |
| `backup` | Backup planning, provider orchestration, execution and snapshots |
| `restore` | Compatibility, conflict resolution, planning and execution |
| `storage` | Directory/archive handling, object repository and import/export |
| `security` | Encryption, hashing, validation and secrets handling |
| `database` | Local indexing, history and operation journals |
| `companion-android` | Optional Android helper |
| `testing` | Test fixtures and mock providers |

Keep UI independent of command parsing and filesystem operations. Long-running operations must be cancellable, observable and executed off the UI thread. Use explicit domain models for a device session, capability, package, selection, backup plan, restore plan, progress event, item result, manifest, snapshot and operation journal. Persist durable work state rather than relying on a screen's lifetime.

## 3. Desktop interface

Use a compact, professional desktop Material 3 design, not a mobile interface stretched over a monitor. Provide light, dark and system themes; consistent typography; restrained rounding; subtle transitions; reduced-motion preference; keyboard navigation; accessible labels and tooltips; sensible minimum window size and responsive resizing. Use virtualized lists for large inventories. Include loading, empty, unavailable, error and disconnected states. Never hide limitations behind colour alone.

Persistent navigation:

- Overview
- New backup
- Restore
- Backup library
- Connected devices
- APK installation
- Operation history
- Settings
- About

The overview shows connected devices, authorization, root/companion status, ADB version and availability, recent backups and operations, backup storage and quick actions. The library must work offline without a connected phone. Operations should continue to have visible status when users navigate to other safe screens.

### 3.1 Persistent bottom status and progress bar

During setup and configuration, show the current wizard step, step number/total, completed and remaining steps, and Back/Next/Cancel controls. Keep selections when moving backwards. Allow revisiting completed steps only when safe; invalidate dependent plans when an earlier selection changes.

During execution, switch to actual overall and current-item progress, phase, package/file, completed/remaining counts, bytes transferred, expected size if known, transfer speed, elapsed time, ETA if calculable, cancellation and expandable diagnostics. Use indeterminate progress when totals are unknown; no invented percentages or ETAs. Distinguish a file transfer finishing from the overall operation completing. Verification is a visible, real phase.

During backup and restore execution, show the reviewed items in the main content area. Show available app labels and icons, package IDs, sizes and expandable APK components. Follow the active item by default and offer manual scrolling. Drive status and progress from the engine. Keep item results and the timestamped diagnostic log available on the result screen after completion, failure or cancellation. Distinguish a verified staged component from a committed backup item.

## 4. First launch and ADB setup

Search the system PATH, configured Android SDK locations, common SDK directories, application-managed Platform Tools directory and a previously selected custom executable. Validate the executable and version. Prefer a user-configurable system or managed installation.

If missing or incompatible, explain why and offer manual selection or download of official Android Platform Tools. Show real download/extraction progress; use trusted official sources and published checksums when available; safely extract into an app-managed directory. Never silently replace a system installation or assume administrator privileges. Respect existing ADB servers and other tools using them.

Provide actionable diagnostics for missing executables, permission errors, incompatible versions, server conflicts, Linux USB/udev issues, Windows drivers and device communication failures. Do not run the entire app as root or administrator. Never apply privileged host configuration changes without explicit user action.

When ADB is already validated, **Set up a device** opens Connected devices directly. Successful inspection completes setup and returns to the normal status bar with a device-ready state. Setup launched from Backup or Restore returns to that workflow when the required profile is verified.

**Experimental legacy Android support** is a persistent, disabled-by-default option for Android 6.0 and earlier. Compatibility queries may fall back to older ABI properties and explicit current-user reports. Where supported, an equivalent canonical path command may substitute for an unavailable command. Preserve the same authorization, transport identity, current-profile and integrity requirements. Issue #29 extends opt-in experimental inspection to best-effort directory backup and restore on API 8–22 where the required capabilities can be confirmed. Clearly identify unsupported functions and distinguish fixture coverage from hardware compatibility.

## 5. Device discovery, selection and authorization

Automatically discover multiple devices and refresh their status. A dedicated selection page displays manufacturer, model/marketing name if known, Android version/API, serial or connection identifier, USB/wireless method, authorization, root, companion, battery and available storage as accessible.

Recognize authorized, unauthorized, offline, disconnected, recovery, sideload and unknown modes. Recovery and sideload are informational unless an explicitly supported operation exists. For unauthorized devices, guide the user to unlock the device and approve the OS debugging dialog. Never bypass authorization.

Every device-specific operation must bind to the explicitly chosen device and session. Do not silently switch targets after disconnection. Require revalidation of identity, user/profile and capabilities on reconnect. If identity is ambiguous, require reselection.

### 5.1 Wireless ADB

- Android 11+: support modern wireless debugging pairing, six-digit code, manual IP/pairing port, separate connection port, mDNS discovery when supported, refresh and reconnect to previously authorized devices.
- Older Android: support conventional authorized USB-assisted TCP/IP debugging when the device supports it; explain the network exposure and require consent. Distinguish it from modern authenticated pairing. Do not automatically enable debugging or expose ADB on untrusted networks.
- Explain incorrect/expired pairing codes, port confusion, discovery failures, unreachable devices, firewalls and dropped connections. Do not retain pairing codes or silently scan unrelated networks.

## 6. Initialization, root and capabilities

After device selection and authorization, run an observable initialization phase: read device metadata, Android version, users/profiles, accessible storage, package inventory, ADB features, existing root availability, companion presence and provider capabilities. Show real subtask progress and handle unknown or inaccessible metadata gracefully.

### 6.1 Root detection

Detect existing authorized root during device initialization, rather than waiting until the backup fails. Distinguish privileged ADB shell, root available, approval pending, denied, unavailable and unknown. Check actual usable access, not merely presence of a root-manager package or an unlocked bootloader. Explain when an existing root manager may ask for approval on the device. Probes must be bounded, non-destructive and transparent. Use privileged operations only with the owner's explicit consent for the selected operation. Reevaluate on reconnect or permission changes.

### 6.2 Capability model and colour semantics

Each feature, category or app-data item has separate backup and restore capability results. Record required access method, current availability, permissions, supported platform range, alternative providers, limitations, reason for failure/unavailability and expected completeness. Base results on actual device capabilities, not just API levels.

| Colour | Access method | Meaning |
| --- | --- | --- |
| Green | Standard ADB | Works with ordinary authorized ADB, without root or companion |
| Yellow/amber | Companion | Requires the optional companion and relevant user-granted permissions |
| Red | Root | Normally requires existing, authorized root |
| Grey | Unsupported/unknown | No supported provider, not evaluated or not implemented |

Display labels and icons as well as colours. Availability is separate: a red Root badge can coexist with Available when root is authorized. An amber feature may be available when the companion is installed. Unknown is never silently treated as supported. Show the primary and fallback providers and any scope differences.

### 6.3 Attempt without root

Provide a per-feature toggle labelled **Attempt without root** and a global default preference. For root-labelled items, allow legitimate non-root provider discovery and attempts when requested. Run non-destructive checks before writes, never silently escalate privileges, and do not repeatedly retry access-denied operations. If there is no supported fallback, show an explicit unavailable result. Disabling privileged use must apply to the entire requested feature, not just its first step.

When root is unavailable, recommend the companion where it actually offers a supported alternative. Show any partial coverage. Do not imply that the companion can read arbitrary private app data. After fallback evaluation, present the selected provider, its access method and expected coverage. Report partial backups as partial.

## 7. Optional companion application

The native Android helper is not required for ordinary ADB features. Offer installation only when a selected feature genuinely benefits from or requires it; never auto-install. Explain the reason, enabled features, requested permissions, accessed data, and removal options. Allow the user to decline and continue with supported features.

Potential providers: PackageManager labels/icons/structured metadata, usage-access-backed storage statistics where supported, contacts and calendar export/import with appropriate permissions, and user-selected files through documented Android storage APIs. SMS/call history require applicable permissions and roles; support only where legitimate and tested. Account-specific data may not be portable. The companion cannot generally access other apps' private data and must not claim to replace root.

Use version-specific API guards, permission-on-demand, local-only authenticated session-scoped communication, minimal data collection and visible operation state. No unauthenticated network listeners, account requirement, ads, telemetry or unrelated access. Offer manual or explicitly approved post-operation removal only for the companion installed by this app; do not remove a pre-existing instance without consent.

## 8. Backup wizard

1. Select device.
2. Authorize and initialize, including root and capability detection.
3. Select categories.
4. Select apps, files and other items.
5. Configure destination, format, compression and encryption.
6. Review and confirm.
7. Execute.
8. Verify.
9. Display final results.

Support local reusable presets; revalidate all selections against current device capabilities each time. Separate selections, plans and execution so preview never performs unexpected writes.

### 8.1 Content categories

Support granular selection of accessible user apps, system APK exports, supported private app data, shared application files, accessible Android/media and Android/data/OBB content, photos/videos, music, downloads, documents, other shared storage, SD card files, contacts, calendars, supported messages/call history, supported settings, device information and package inventory. Each category shows capability/access label, availability, counts, selection, size estimate, permissions and limitations. Provide Select all available, Deselect all and Reset selection. Do not select unavailable items silently. Exclude identifiable caches, temporary files and unnecessary generated data by default. Protected credentials, keys, security-sensitive databases and partitions are outside ordinary backup scope.

### 8.2 Application selection screen

Display a compact searchable, sortable, virtualized table/list. Each row contains:

- App icon and human-readable label, with a generic icon/package identifier fallback.
- Package ID, version name and version code.
- APK size (all relevant splits), data size if accessible, estimated total backup size.
- User/system classification and Android user/profile.
- Separate APK and app-data selection controls and per-operation capability indicators.
- Clear reason/tooltip for disabled data controls and any partial support.

Sort ascending/descending by name, package ID, APK/data/total size, version, installation/update date when known, capability or selection. Filter by user/system, selected, data support, root, companion, unavailable, and Android user/profile. Search by name or package ID. Offer bulk APK and supported-data selection. Display selected counts and running size totals, distinguishing unknown size from zero. Load expensive metadata asynchronously and cache only what is appropriate for the current session. Do not require the companion merely to back up accessible APKs.

### 8.3 APK backup

Discover and preserve every accessible base, configuration and feature split APK belonging to each selected package. Store package/version metadata, split identities, signing certificate fingerprints, SHA-256 hashes and architecture compatibility where determinable. Verify expected components; never merge or modify signed APKs. Missing splits must be reported rather than ignored. System APKs may be exported, but ordinary reinstall does not recreate privileged system-app status.

### 8.4 App data backup

Use interchangeable providers for supported shared files, legacy Android backup mechanisms, supported debuggable-app export, documented user-authorized app exports and existing authorized root. Evaluate per app and profile. Legacy ADB backup is not universal; Android 12 restricts private-data exports for ordinary non-debuggable apps targeting API 31+, and behavior may differ on newer devices. Do not present APK-only backups as app-data backups.

Record each data outcome as complete within supported scope, partial, not selected, unsupported, skipped or failed. Explain hardware-backed keys, encrypted app storage, app versions, device-specific configuration and cross-device limitations. Never promise working login sessions or portability of private data. Privileged providers must exclude protected credentials, respect all relevant boundaries and use only existing approved access. Defer providers that cannot be made safe and reliable.

### 8.5 Personal files

Provide an accessible-storage browser with directory/file selection, recursion, filters, exclusion patterns, counts, estimated sizes, large files, Unicode names and empty directories. Preserve original paths and available timestamps in manifests. Avoid traversing symlinks outside selected scope. Detect files changing during backup and report consistency limitations. Handle Windows reserved names, filename restrictions and case collisions reversibly; never silently drop or overwrite items.

### 8.6 Supported system settings

Implement individual allowlisted settings with version-aware read/write handlers, e.g. supported display, sound and general user preferences. Display readable name, source/target value, capability, compatibility and confirmation requirement. Restore only with granular confirmation, optionally recording previous values for rollback. Never blindly restore whole settings databases or alter security controls, parental controls, device administration, accounts, credentials or device identifiers.

## 9. Storage and backup formats

Support local drives, external drives and mounted network storage (SMB/NFS via OS filesystem access). Preflight existence, permissions, space where determinable, filesystem limitations, collisions and destination availability. Warn if atomic rename or reliable locking cannot be guaranteed.

### 9.1 Directory backups and portable archives

- Directory format: ordinary inspectable files, APKs, supported data and metadata in a documented hierarchy when unencrypted; managed repositories may use content-addressed objects and manifests with a materialized folder export option.
- Portable archive: single compressed, self-contained file with all content necessary to restore the chosen snapshot. Choose and document a stable archive/container format and safe extraction rules.

Both formats use versioned manifests independent of the SQLite index. Include backup ID/name/time, format version, source device and Android/profile metadata, requested and captured items, failures/skips, provider/capability and completeness information, original paths, sizes, hashes, app/version/split/signing metadata, compression/encryption information and dependencies if applicable. Avoid absolute host paths in portable metadata. Use relative validated object references. Document migration and unknown-version handling. An imported backup must not require its original computer's database.

### 9.2 Optional password-based encryption

Use an established authenticated encryption library/construction (e.g. AES-256-GCM) with Argon2id password derivation, random salts, unique nonces and authenticated manifests. Use reviewed streaming/chunked primitives suitable for large files, not invented cryptography. Version and document encryption metadata and enforce bounded KDF parameters for untrusted imports. Protect archives and directory repositories; explain that encrypted directory contents will not be human-readable plaintext. Never log/store plaintext passwords; avoid plaintext temporary files where possible and document unavoidable exposure. Wrong passwords and authentication failures must block restore before target writes. Explain that forgotten passwords cannot be recovered. Do not deduplicate across independent encryption domains or silently compromise confidentiality to deduplicate.

### 9.3 Library and history

Use SQLite as a rebuildable index, not the sole copy of backup metadata. Display backup name/device, creation/last verification dates, logical/physical size where applicable, type, app/file counts, encryption, completeness, integrity and location. Search/filter; rename/tag/describe; browse contents offline; import/export; verify; restore individual items; reveal files in the OS file manager; remove index entries; delete data only with separate confirmation. Preserve history and support rebuilding the database from manifests. Distinguish an offline external destination from a missing/deleted backup.

### 9.4 Incremental snapshots and deduplication

Use immutable logical snapshots and content-addressed SHA-256 objects for managed unencrypted repositories (or appropriately isolated encrypted repositories). Reuse identical verified content, store changed/new items and record removals without rewriting historical snapshots. Show logical vs actual physical storage. Metadata-only unchanged detection is an optimization, not proof; document limitations and verify content as required. A portable export is self-contained by default. Use transactional reference tracking, safe garbage collection, interrupted-write cleanup and repository locking. Never delete an object referenced by any committed snapshot. Design snapshot-compatible manifests from the MVP even if deduplication ships later. Include backup-to-backup and backup-to-device comparison (added, removed, modified, unchanged) when advanced storage is implemented.

## 10. Backup review

Before any execution, show source device, transport, Android/profile, root and companion status, categories and counts, applications with separate APK/data choices, files/directories, estimated size and unknown-size items, destination, format, compression/encryption, unsupported/excluded items, user actions and expected limitations. Provide expandable individual items and access colours. Allow backtracking without losing selections. Revalidate capability and space and require explicit confirmation. A changed plan must be reviewed again.

## 11. Restore wizard

1. Select/import backup.
2. Select target device.
3. Authorize and initialize target.
4. Verify backup integrity before target writes.
5. Select individual content.
6. Analyze compatibility.
7. Resolve conflicts.
8. Review planned changes and confirm.
9. Execute.
10. Verify restoration.
11. Display final results.

Support original-device restoration and migration to compatible devices; do not assume full portability. Allow granular restore of applications, files and supported provider data/settings. Provide a dry-run preview with no writes to the target.

Use expandable snapshot categories with per-category bulk selection and a mixed state when only some items are selected. Show selected counts and sizes. Display available APK labels and icons alongside package IDs and versions, with generic fallbacks for missing metadata. Support search and sorting, and distinguish unassessed compatibility from reviewed availability.

### 11.1 Compatibility analysis

Check target Android/API, CPU/ABIs, APK compatibility, installed package versions and signing certificates, required splits, available space, root and companion, user/profile, filesystem and data portability. Account for signature lineage only where verified and supported. Classify as compatible, compatible with warning, permission/companion/root required, conflicting, unsupported or unknown. Let the Android package manager make final installation decisions; never bypass platform restrictions. Verify all required archive objects and integrity before target modification.

### 11.2 Conflict handling

Ask individually with an Apply to all option for equivalent conflicts only. App cases include newer/older/same version, signature mismatch, existing app data and missing splits. Offer supported options: keep installed version, install backed-up version if compatible, restore data only if compatible, skip or cancel. Do not silently uninstall apps or circumvent downgrade/signature restrictions. Any explicitly supported uninstall/replacement with potential data loss requires a separate informed confirmation. File conflicts: keep, replace, keep both with safe rename, skip or cancel; apply-to-all only within the relevant conflict class. For settings display old and proposed values. Show all resulting planned changes and exclusions on the final review page.

### 11.3 Execution

Build an explicit dependency-aware restore plan. Install and validate applications before restoring compatible app data. Use only supported providers and validated destination paths. Do not overwrite protected partitions or blindly transplant private directories across incompatible environments. Privileged data providers must account for permissions, ownership and platform-specific requirements; skip when safe handling is not established. Request explicit approval before a necessary reboot; never reboot automatically. Record every item result. Do not promise all-or-nothing rollback; explain which changes are reversible.

## 12. Verification and final report

Backup: verify expected file presence, sizes, SHA-256 hashes, archive readability, manifest validity, split completeness and metadata consistency, encryption authentication and selected-vs-captured items. A locally calculated hash alone cannot prove the source file was stable during transfer; distinguish source-to-destination verification where supported from stored-object integrity.

Restore: verify package presence/version/signing information where available, installation outcome, file presence/size/hash, supported settings readback and provider-specific validation. Distinguish transfer integrity from app functionality; do not claim apps launch or data works without actual testing.

Final classifications: **Completed and verified**, **Completed with warnings**, **Partially completed**, **Failed**, **Cancelled**. A required selected item that fails or is skipped prevents an unqualified success. Provide counts, item-level statuses, reasons, retry eligibility and sanitized JSON/plain-text report export. Verification is mandatory for anything labelled verified.

## 13. Interruptions and recovery

Handle USB/wireless disconnects, server errors, device reboots, storage exhaustion, destination disconnects, network filesystem failures, process errors, permissions changing, cancellation and desktop termination. Journal operations durably. Write incomplete content to temporary locations and commit only verified objects/snapshots; use atomic finalization where supported, otherwise a documented safe commit marker/protocol. Never display incomplete work as a committed valid snapshot.

Resume interrupted backups from verified completed objects after revalidating the same source and destination. Restart an individual incomplete file in the MVP; byte-level resume is optional later. For partial restores, reconcile actual state, show completed and pending actions, avoid automatically repeating writes or destructive actions, and require confirmation before resuming. Cancellation must not delete unrelated data or promise undo of completed target writes.

## 14. Additional device management

### APK installer

Standalone screen for single APK or a matching split APK set, drag-and-drop/file picker, preview of package/version/signature/compatibility, explicit target selection, real installation progress and result, common error explanations. Install only user-selected files; do not automatically disable device security or bypass installation restrictions.

### Device information

Read-only device page: manufacturer/model, Android/API, build fingerprint, security patch, kernel, ABIs/CPU, RAM, storage, battery, transport, authorization, root, companion, profiles and relevant capabilities where accessible. Allow sanitized copying/export. Avoid unnecessary identifiers; omit sensitive serials and identifiers from exported reports by default.

## 15. Diagnostics, settings and security

Expandable diagnostic panel with timestamps, operation IDs, redacted command descriptions, exit codes, sanitized stdout/stderr, connection events, provider decisions and verification/errors. Filter by operation/severity; copy/export sanitized logs. Do not log passwords, pairing codes, tokens, private file contents, message contents or unnecessary personal information. Log retention is configurable.

Settings: theme/reduced motion, destination, format, compression/encryption defaults, ADB location and managed tools preferences, wireless discovery, companion preferences, attempt-without-root default, backup exclusions, verification preferences, log retention and safe concurrency limits. Reset to defaults. Essential verification cannot be disabled while retaining a verified label.

Local-first/offline-capable. Network use is limited to user-requested official tools downloads and authorized device connectivity. Treat backups, APKs, paths, device output and metadata as untrusted. Prevent archive traversal, unsafe links, resource exhaustion, decompression bombs, filename collisions, command injection and malformed/unsupported manifests. Never execute backup content. Use structured process arguments, validate remote arguments as well as host paths, and bound process time/output. Manage subprocesses, cancellation and streams safely. Use least privilege. Explicitly preserve Android authorization and profile boundaries.

## 16. Delivery roadmap

Later milestones are requirements for the full product, not prerequisites for the first release. Unimplemented functionality must be clearly labelled or omitted from production UI.

| Milestone | Deliverables |
| --- | --- |
| 1 — Foundation | Gradle project, Compose Material 3 shell/navigation, bottom status bar, ADB discovery/configuration, USB/wireless connectivity, authorization, initialization/root detection, device info, capability engine |
| 2 — Backup | Real app inventory/icons/metadata, selection/sorting/filtering, split APK and accessible shared-file backups, directory format, versioned manifests, review, real progress, hashes, basic interruption recovery, reports |
| 3 — Restore | Import/library/history, restore wizard, compatibility/conflicts, APK and file restoration, verification, APK installer |
| 4 — Storage expansion | Portable archive, optional encryption, incremental content-addressed repositories, comparison, expanded recovery |
| 5 — Android expansion | Optional companion, supported contacts/calendar/storage statistics, settings read/write, supported legacy and authorized-root data providers, expanded profile support; other categories only after capability and safety testing |
| 6 — Distribution | Accessibility and performance improvements, wider device testing, Windows/Linux packaging, CI and documentation |

Milestones 1–3 constitute the first functional MVP. Root detection and capability labels belong in the initial MVP even if root-data providers are implemented in milestone 5. The UI must distinguish planned providers from actually available ones. Maintain extension points from day one without requiring every future module to be fully built.

## 17. Acceptance and testing

### MVP end-to-end acceptance

- With no ADB installed, the setup page detects absence and offers manual selection or an approved official download; successful validation updates status.
- With multiple devices, authorization and target selection remain correct; no command accidentally affects another device.
- Initialization reports root status, companion state and capabilities truthfully; unavailable items cannot appear successfully backed up. The attempt-without-root preference never escalates privilege.
- A real device can be inventoried, searched/sorted, and selected for base/split APK and accessible-file backup. The user can review, transfer, verify and inspect the resulting manifest and library entry.
- A directory backup can be imported on another installation without the original SQLite database. The user can dry-run, resolve conflicts and restore compatible APKs/files to an explicitly chosen authorized target and see verified outcomes.
- Disconnecting or cancelling a backup does not commit an incomplete snapshot; a completed verified item can be reused on safe resume. A restore interruption accurately reports partial changes.
- Corrupted backup content is detected before restoration writes. Missing splits, unavailable providers, unknown sizes and per-item failures are visible, not replaced with fabricated success.
- Windows and Linux builds compile and are documented; test and support claims reflect actual evidence.

### Test coverage

Unit/integration tests: ADB discovery and process handling; device-state parsing; authorization/root/capability and fallback logic; metadata and split parsing; sorting/filtering; planning; path validation; manifest round trips and format versions; hashing; archives; encryption; conflict resolution; cancellation; journal recovery; SQLite indexing; incremental references and garbage collection when implemented. Use fake ADB only in explicit tests/demo mode.

Representative matrix: Android 6, 8/9, 10, 11, 12, recent releases and latest stable; stock/OEM/custom ROM; rooted/non-rooted; USB/wireless; multiple devices; Windows and Linux. Use emulators and real devices where available. Document tested vs intended support, including limitations and untested paths.

## 18. Required deliverables

Complete source, Gradle wrapper and configuration, Apache-2.0 license, README, Linux/Windows build and launch instructions, architecture documentation, backup format specification, capability/compatibility matrix, user and companion documentation, security/privacy notes, automated tests, CI configuration, release packaging and implementation roadmap. Include known limitations and unfinished functionality. Follow `AGENTS.MD` for implementation and reporting.
