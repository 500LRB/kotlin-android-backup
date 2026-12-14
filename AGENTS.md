# AGENTS.MD — Coding Agent Instructions

## 1. Mission and source of truth

Implement the Android backup and restoration utility described in [`SPEC.md`](SPEC.md). This is an implementation project, not a UI mockup exercise. Deliver a reliable, local-first Kotlin/JVM desktop application for Linux and Windows, with Compose Multiplatform and Material 3, using authorized Android Debug Bridge (ADB) communication.

- `SPEC.md` defines product behavior, scope, milestones and acceptance criteria. Read it in full before implementation.
- This file defines engineering practices and the agent's workflow. Follow more recent explicit maintainer instructions when they change the requirements; document consequential changes rather than silently diverging.
- The project name is undecided. Use a temporary name and centralized branding.
- Original source is Apache-2.0 licensed. Respect third-party licenses.
- Prefer an end-to-end functional MVP to a broad but nonfunctional interface. Milestones 1–3 are the initial MVP; milestones 4–6 expand storage, Android capabilities and distribution.

## 2. Starting work

1. Inspect the existing repository, its build files, documentation, working tree and tests. Do not overwrite existing user changes or recreate working modules without justification.
2. Determine the available JDK, Gradle, Kotlin, Compose, Android SDK and ADB environment. Select stable, mutually compatible versions if not already pinned. Verify against official documentation when needed. Do not invent dependency versions or claim a toolchain works without building it.
3. Establish a small, ordered implementation plan tied to the roadmap in `SPEC.md`. Identify dependencies, assumptions and blockers.
4. Create or update the Gradle project, wrapper and version catalog. Preserve reproducible build configuration.
5. Implement the next useful vertical slice, including its domain model, backend, UI, error states, tests and documentation. Build and test before progressing.
6. Keep an implementation status document (recommended `docs/IMPLEMENTATION_STATUS.md`) with completed, partial, planned, blocked and untested features. Update it based on actual results.

If the environment lacks Android devices, SDK components, network access or another prerequisite, implement and test what can be exercised locally, report the exact missing prerequisite, and distinguish mock results from real-device results. Do not stop all implementation merely because physical-device testing is unavailable. Never present hypothetical success as actual success.

## 3. Architectural and code conventions

- Kotlin/JVM, Compose Multiplatform for Desktop, Material 3, Gradle Kotlin DSL, coroutines/Flow, Kotlinx Serialization and SQLite are the chosen foundation.
- Keep dependencies pinned. Add dependencies only when justified; prefer maintained libraries over reinventing platform functionality, cryptography or archive parsers.
- Use domain interfaces and injected providers for ADB execution, device discovery, capability evaluation, backup and restore providers, storage, clocks and other testable boundaries.
- Keep command parsing, process creation, file access and persistence out of composables. UI observes immutable screen state and dispatches typed actions.
- Use structured concurrency, lifecycle-owned scopes, bounded parallelism and appropriate I/O dispatchers. No `GlobalScope` or blocking work on the Compose UI thread.
- Represent unknown, unavailable, partial and failed states explicitly. Avoid nullable or boolean shortcuts that conflate unknown with false or unsupported with not implemented.
- Prefer small, cohesive classes/functions, clear names, immutable domain models and straightforward implementations. Explain non-obvious safety, consistency and platform decisions in comments; do not narrate obvious code.
- Keep build artifacts, credentials, local SDK paths, backups, test-device data and temporary files out of version control.
- Preserve Windows/Linux portability: use JVM path/filesystem APIs, avoid host-shell assumptions, handle platform-specific executable names and filename restrictions, and test path handling.
- Do not over-engineer future milestones. Maintain clean provider interfaces and versioned formats now, while deferring unnecessary implementations.

## 4. UI implementation rules

Follow the compact, desktop-oriented Material 3 design in `SPEC.md`. Use consistent spacing, typography, dark/light/system themes, keyboard access, accessibility labels, sensible focus order and virtualized app/file lists.

The persistent bottom bar is a required feature. It represents wizard steps before execution and real task progress during execution, including verification. Do not fabricate sizes, progress, transfer speeds, ETAs, app icons, versions, device details or successful results. Display unknown values explicitly and use indeterminate progress where appropriate.

Use the exact capability convention:

| Colour | Label | Meaning |
| --- | --- | --- |
| Green | ADB | Standard authorized ADB provider |
| Yellow/amber | Companion | Optional companion and relevant permissions required |
| Red | Root | Existing authorized root required |
| Grey | Unsupported/unknown | Unavailable, untested, not evaluated or not implemented |

Access-method labels are distinct from availability. Show text/icons alongside colours. Evaluate backup and restore separately. Provide explanations for disabled controls, and ensure users can distinguish partial coverage from complete supported coverage.

Root detection belongs in initialization. Include **Attempt without root** as a per-feature preference with a global default; restrict it to legitimate non-privileged alternatives. When root is absent, recommend the companion only if it provides a supported fallback. Do not imply that installing the companion grants arbitrary private app-data access.

Production UI must not contain buttons that pretend to perform successful operations. Hide unfinished features or mark them clearly as not implemented. Explicit demo mode may use sample data, but it must be labelled and isolated from production device operations.

## 5. ADB and device safety rules

- Discover and validate ADB from PATH, SDK directories, user-selected locations or app-managed Platform Tools. Offer an official download only with consent. Do not replace system binaries silently.
- Do not run the desktop app as root or administrator. Do not silently change udev rules, drivers, firewalls or host security settings.
- Bind every device-specific command to the selected authorized device/session. Never silently fall back to another connected device. Revalidate after reconnect; ask for selection when identity is ambiguous.
- Use structured host process arguments; do not build shell strings by concatenating untrusted input. Treat remote-shell arguments as a separate validation/escaping boundary. Bound process duration, output and concurrency; drain both output streams safely; check exit status; handle cancellation and subprocess cleanup.
- Treat ADB stdout/stderr, package labels, paths and device metadata as untrusted. Use parsers that tolerate version/OEM differences and expose parse errors instead of silently inventing values.
- Never bypass ADB authorization, Android permission boundaries, device administration, parental controls, account protections, bootloader locks or platform installation restrictions. Never root a device, install exploits or weaken SELinux.
- Existing root support must be non-destructively detected during initialization, explicitly approved and scoped to the intended device and feature. Do not infer root from an installed manager alone. No silent privilege escalation or repeated denied attempts.
- Wireless debugging must be explicitly authorized. Distinguish modern pairing from legacy TCP/IP debugging. Do not retain pairing codes or expose debugging to untrusted networks automatically.
- Do not execute destructive commands, uninstall apps, change settings, reboot or write to a connected device as part of development/testing without the owner's explicit approval for that action. Use test fixtures/emulators for automated write tests.
- Do not use an actual personal phone as an unrestricted test fixture. Use authorized, explicitly designated devices for manual testing and document the test scope.

## 6. Backup, restore and storage invariants

These are correctness requirements, not optional optimizations.

1. **Selection is not execution.** Device initialization and preview may read supported metadata, but configuration and dry-run must not perform unexpected writes. Construct explicit immutable plans and require confirmation before execution. Revalidate if the target, source or plan changes.
2. **Preserve APK sets.** Track base and all expected splits, package/version/signing metadata and hashes. Missing components must prevent an unqualified success. Do not modify signed APKs.
3. **Truthful data scope.** Separate APK and app-data outcomes; do not represent partial or unsupported data as backed up. Private app data is not universally accessible, and the companion is not a permission bypass.
4. **Verify before commit.** Stage incomplete backup content, verify expected objects and hashes, then commit the snapshot with atomic finalization or a documented filesystem-safe protocol. Never mark incomplete content as a valid committed backup.
5. **Portable manifests.** Backups must be interpretable without the original SQLite database. Version the format, preserve relative validated paths and document compatibility. The database is a rebuildable index.
6. **Verify before target writes.** Validate imports, required objects, archive structure, hashes and encryption authentication before restoring. Reject unsafe paths, malicious links, malformed metadata and resource exhaustion conditions.
7. **No implicit destructive conflict handling.** Ask individually, with Apply to all scoped to equivalent conflicts. Never silently uninstall, overwrite or downgrade. Explicitly show data-loss risks and require separate informed approval where appropriate.
8. **Respect compatibility.** Restore supported apps before compatible app data. Do not blindly transplant protected directories or override Android package-manager restrictions. Never promise login/session portability or complete device cloning.
9. **Durable recovery.** Journal completed items and planned operations. Reuse only verified objects after revalidating context. Reconcile actual device state before resuming a partial restore; require confirmation and never automatically repeat destructive changes.
10. **Snapshot independence.** When incremental storage is implemented, historical manifests remain immutable. Never collect an object still referenced by a committed snapshot. Portable exports are self-contained by default.
11. **No fake verification.** Distinguish local content integrity, source-to-destination verification and actual application functionality. Report individual failures, skips, warnings and cancellation.
12. **No protected secrets.** Ordinary backup categories must not include protected credentials, encryption keys, security-sensitive databases or protected partitions. Enforce supported scope, device authorization and profile boundaries.

## 7. Security and privacy

Treat imported archives, APKs, device output, filesystem paths, manifests and metadata as potentially malicious. Validate before use. Protect against path traversal, unsafe symbolic links, command injection, unexpected archive expansion, filename collisions and resource exhaustion. Do not execute imported content. Fail closed on ambiguous or unsafe destinations.

When adding encryption, use reviewed authenticated encryption and password derivation libraries, documented format versions, random salts and unique nonces. Never implement novel cryptography. Enforce resource bounds on untrusted KDF settings. Do not store or log passwords, tokens, pairing codes, private file contents or messages. Avoid plaintext temporary artifacts where practical and document remaining exposure.

Keep networking limited to approved official tools downloads and explicitly authorized device communication. No telemetry, ads, required accounts, automatic cloud uploads or unrelated background network activity.

The companion must be optional, installed only after consent, request only necessary Android permissions, communicate through authenticated session-scoped channels and respect documented APIs. It must not weaken platform security or claim to retrieve arbitrary private data. Remove it only after explicit approval; do not remove pre-existing installations indiscriminately.

## 8. Implementation sequence

Follow the milestone definitions in `SPEC.md`.

### Milestone 1 — Foundation and connectivity

Build a working desktop shell, themes/navigation, persistent bottom wizard status, ADB discovery/configuration, device list and authorization, USB and supported wireless pairing, read-only device info, initialization and root/capability detection. Test parsers, connection states and device isolation.

### Milestone 2 — Backup

Implement real package inventory and metadata, split APK and accessible-file selection, sorting/filtering, review, directory backups, manifests, real transfer progress, verification, basic interruption recovery and final reports. Demonstrate an end-to-end backup through the UI.

### Milestone 3 — Restore

Implement import, library/history, compatible APK and personal-file restore, preflight verification, dry-run, conflicts, review, restore verification and standalone APK installer. Demonstrate the round trip with authorized test data. These three milestones form the MVP.

### Milestones 4–6 — Expansion

Implement portable archives, password encryption, incremental snapshots and deduplication, comparison, advanced recovery; then optional companion, supported settings/contacts/calendars and legitimate data providers; finally improve accessibility, compatibility, performance, packaging and documentation. Keep unfinished capabilities clearly identified. Root and companion providers must be independently validated before marking them available.

## 9. Build and test workflow

Use the repository's Gradle wrapper, not an arbitrary system Gradle installation. Inspect actual module/task names before invoking module-specific tasks. Typical commands, once the wrapper and appropriate tasks exist:

```bash
# Linux
./gradlew tasks --all
./gradlew build
./gradlew test
```

```powershell
# Windows
.\gradlew.bat tasks --all
.\gradlew.bat build
.\gradlew.bat test
```

Document actual desktop run and distribution commands in the README after establishing the module structure. If the optional Android module needs an SDK, keep the desktop development/test workflow usable without unnecessary Android SDK requirements when practical. Do not claim these commands passed until actually run.

Testing expectations:

- Unit-test ADB discovery/command handling, device states, capability and fallback decisions, metadata, split sets, sorting/filtering, backup/restore planning, manifest validation, hashing, conflict resolution and journal state transitions.
- Integration-test filesystem staging/finalization, backup import, corruption detection, cancelled/interrupted operations, database rebuilding and device isolation with a fake ADB backend.
- When implemented, test archive traversal protections, encryption authentication/wrong passwords, snapshot references and garbage collection.
- Exercise unauthorized, offline, disconnected, multi-device, denied-root, unavailable-companion and insufficient-space states. Test target changes and restore interruptions.
- Use temporary directories and synthetic test files. Do not require real personal data, real passwords or physical-device access in default automated tests.
- Test real Android devices/emulators where available: API 23 through current versions as specified, stock/OEM/custom ROMs, rooted/non-rooted, USB/wireless. Document actual test coverage and distinguish real-device tests from mocked behavior.
- Add Windows/Linux CI for build and automated tests where feasible. Do not imply hardware compatibility merely because CI passes.

Before declaring any milestone complete, compile the relevant modules, run relevant tests, manually exercise the implemented workflow where possible and compare results to `SPEC.md` acceptance criteria. Fix regressions introduced by the change. Report skipped tests and exact reasons.

## 10. Documentation and deliverables

Maintain the following as implementation progresses:

- `README.md`: project overview, actual capabilities, prerequisites, build/run/test steps, screenshots where useful and known limitations.
- `LICENSE`: Apache License 2.0.
- `docs/ARCHITECTURE.md`: module boundaries, domain models and operation state flow.
- `docs/BACKUP_FORMAT.md`: versioned manifest and repository/archive format, compatibility, integrity, encryption and recovery guarantees as implemented.
- `docs/COMPATIBILITY.md`: supported versus tested platform/device combinations, per-feature capability matrix and known limitations.
- `docs/SECURITY.md`: authorization, root and companion boundaries, privacy, threat model and supported backup scope.
- `docs/IMPLEMENTATION_STATUS.md`: milestone progress, incomplete features, test evidence, blockers and next steps.
- User and companion documentation when their workflows exist, plus reproducible builds, automated tests, CI and packaging instructions.

Suggested paths may be adapted to repository conventions. Do not write documentation that promises unimplemented behavior.

## 11. Reporting and completion

Open a pull request when repository changes are ready for review and include its link in the completion summary. If the work already has a pull request, update that branch and link the existing request.

For every fully resolved GitHub issue, include an explicit closing keyword and issue number in the pull request description (for example, `Closes #123`). List each resolved issue separately so GitHub closes it automatically when the pull request is merged into the default branch. For partially resolved or unresolved issues, use a non-closing reference and document the remaining work.

At the end of a work session, give a concise, evidence-based summary of:

- What was implemented and which milestone/acceptance criteria it addresses.
- Important files or architecture decisions changed.
- Commands actually run and their results, including tests that failed or were not run.
- Features that are partial, unimplemented, blocked or only tested with mocks.
- The next practical implementation step.

Make reasonable reversible engineering decisions independently; document assumptions and trade-offs. Seek maintainer clarification for genuinely blocking product decisions, unsafe operations or irreversible actions. Do not overwrite unrelated user work, fabricate results, claim a full backup when only APKs/files were captured, or describe a milestone as complete just because its screens exist.

At the beginning of every new task, fetch the latest remote branch state and verify that the working branch is based on the intended current commit before beginning implementation.

**Definition of done:** The feature has a real backend, honest UI states, appropriate error handling and verification, tests or documented validation, and documentation matching the implemented behavior.
