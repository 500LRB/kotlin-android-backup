# Android Backup

A Kotlin desktop application for inspecting authorized Android devices and backing up and restoring APK sets and accessible shared files. [Implementation status](docs/IMPLEMENTATION_STATUS.md)

## Build and run

Install a 64-bit JDK 21 and set `JAVA_HOME`. The wrapper downloads the pinned Gradle version on first use and checks the distribution’s SHA-256. Initial dependency resolution requires network access. The desktop build and tests work independently of the Android SDK and connected devices. A graphical desktop is required to open the application.

| Task | Linux | Windows PowerShell |
| --- | --- | --- |
| Build and test | `./gradlew build test` | `.\gradlew.bat build test` |
| Launch | `./gradlew :desktop-app:run` | `.\gradlew.bat :desktop-app:run` |

## Package and download

Run packaging on the OS and architecture you want to distribute. Use a JDK 21 that includes `jpackage`. On Debian or Ubuntu, install `dpkg-dev` and `fakeroot`. On Windows, extract the WiX 3.14.1 binaries and add the directory containing `candle.exe` and `light.exe` to `PATH` before starting Gradle. [WiX 3.14.1 download](https://github.com/wixtoolset/wix3/releases/tag/wix3141rtm)

| Task | Linux | Windows PowerShell |
| --- | --- | --- |
| Build an app directory with a bundled runtime | `./gradlew :desktop-app:createDistributable` | `.\gradlew.bat :desktop-app:createDistributable` |
| Build a native installer on the matching host | `./gradlew :desktop-app:packageDeb` | `.\gradlew.bat :desktop-app:packageMsi` |
| Build an executable fat JAR | `./gradlew :desktop-app:packageUberJarForCurrentOS` | `.\gradlew.bat :desktop-app:packageUberJarForCurrentOS` |

The app directory and native installers are under `desktop-app/build/compose/binaries/main/`. The installers bundle a Java runtime. Fat JARs are under `desktop-app/build/compose/jars/` and include the app, dependencies and native libraries for the build platform. Run the JAR on the matching OS and architecture using `java -jar <file>.jar` with Java 21 or later.

GitHub Actions runs **Desktop build** to compile and test the proposed merge on Linux and Windows, and separately exercises the opt-in API 22 backup/restore test on a disposable Linux-hosted emulator. That integration check fails if the test is skipped. Each job uploads its available JUnit XML and HTML test reports (and the emulator log for the API 22 job), including on failure. **Desktop packages** still runs only on pushes to `main`, including merges; each platform must pass `gradlew build` on the merged commit before its installers and fat JAR are generated.

This emulator check covers the experimental API 22 fixture only; it does not establish physical-device or modern Android compatibility. To prevent merges with outdated or failed checks, configure required checks for `main` with the up-to-date branch requirement: `Build and test (linux-x64)`, `Build and test (windows-x64)`, and `Android API 22 integration test` (after its first successful run).

In GitHub, open **Actions**, select a successful **Desktop packages** run and download the ZIP for your system from **Artifacts**. Linux x64 has `android-backup-linux-x64-deb` and `android-backup-linux-x64-jar`. Windows x64 has `android-backup-windows-x64-msi` and `android-backup-windows-x64-jar`. Extract the ZIP before running the installer or JAR. [Compatibility matrix](docs/COMPATIBILITY.md)

## Inspect a device

1. Open **Set up a device**. With validated ADB, the app opens **Connected devices**. When configuration is required, Settings validates an ADB executable from PATH, Android SDK locations or the app-managed folder. Use **Browse** and **Validate ADB** to select an official executable manually. Clear the path and validate to return to automatic discovery. If tools are missing, the **Official Platform Tools** link opens the Android developers’ download page.
2. Connect the device by USB and approve the OS debugging dialog. Alternatively, use **Wireless debugging** on Android 11 or later. Pair using the IP, pairing port and six-digit code from the device. Then connect using its separate connection port. Advertised endpoints can be listed with **Discover with mDNS**.
3. In **Connected devices**, choose an authorized row. Checking existing root with a root manager is optional and may prompt on the device. Choose **Inspect** to read system properties, current user, visible profile IDs, package count, storage, battery and shell privileges. The bottom bar shows the current phase and supports cancellation.
4. Setup completes after inspection. **Device information** shows the result, field-level unknowns, capability explanations and a copyable report that omits the connection ID. If the target disconnects or its transport changes, select it again.

On x64 Linux or Windows, Settings can download Google Platform Tools 37.0.3 after you accept the SDK terms. It verifies the archive and installs its ADB runtime in a new managed directory. Existing tools are never replaced.

In **Wireless debugging**, save or forget up to 16 connection addresses. Choose an address and press **Connect** to reconnect. For older devices, inspect an authorized USB connection first. Enable legacy TCP/IP only on a trusted private network. This restarts ADB on port 5555 without modern TLS pairing. Connect manually, reselect and inspect. Disable debugging when finished.

**Experimental legacy Android support** in Settings enables best-effort operations before Android 6.0. API 8–22 remain untested on hardware. Unsupported operations can fail or be skipped. [Requirements and limits](docs/COMPATIBILITY.md#experimental-legacy-android)

To reboot an inspected device, open **Reboot device** on Overview, choose a mode and confirm the target. Available modes depend on the device. Select the device again after it reconnects.

The app remembers theme, custom ADB path and the default **Attempt without root** preference. Pairing codes and full inspection reports remain transient. The official Platform Tools installation retains its own authorization records.

### Saved device profiles

After inspection, **Settings → Saved device profiles** shows last-known device summaries. The app remembers names and small icons locally when a stable Android ID and user are available. Each reconnect still requires authorized inspection. **Remove profile** deletes that summary. **Clear shared previews** independently removes saved previews for all devices. Unconfirmed shared names and icons are hints until checked against the selected APK. Existing backups and the active session are unchanged. Inspecting the device again can create a new profile.

## Create a directory backup

Choose **New backup** on Overview or in the sidebar. Complete device inspection if prompted. Expand a category to select individual APKs, files or folders, or use its **Select all** checkbox. Search by package ID, path or loaded app name. **Load app details** refreshes versions, sizes and matching cached previews in expanded categories. Only selecting an app can download its base APK for a missing preview (up to 16 MiB). **Estimate selected sizes** fills in missing size information. Selecting a folder includes its eligible descendants. Hidden entries, cache folders and symbolic links are excluded.

In **Settings → Backup exclusions**, enter one case-sensitive file or folder name per line. Use `*` for any number of characters and `?` for one, for example `*.tmp`. Matching folders exclude their entire subtree. Save a blank list to clear. Saving changes resets selection. **SD card files** lists the six public folders on confirmed removable volumes. At restore, files go into separate Volume-ID subfolders in the target profile’s public storage.

Choose a writable destination and select **Review**. Check the source device, Android user, destination and selected apps or files. Expand an app to inspect its APK split names and sizes. **Confirm and back up** starts transfer and verification. The bottom bar shows overall and current-file progress, speed and file ETA when available, and offers cancellation even when you navigate away. The execution queue shows each selected app, file and folder, with expandable APK components and live status. Turn off **Follow active item** to browse independently. Open **Show diagnostic log** for timestamped phases, warnings and errors. The results retain the queue and show the committed snapshot location when available. To retry interrupted work, inspect the same profile, choose the original destination and open **Interrupted backups**. Recheck the saved selection, review and confirm. Older journals or very large selections require manual reselection. Staged files are hashed again before reuse. [Directory format and recovery](docs/BACKUP_FORMAT.md)

In **Settings**, **Allow large backups** raises the bounded folder listing and manifest limits. A fresh installation can import these snapshots with the setting off. **Fast backup** uses size and modification time for the final recheck of eligible personal files. Transfer SHA-256 checks still apply, and backups that use the lighter recheck finish with a warning because changes can preserve size and timestamp. Both options are off by default. [Limits and verification](docs/BACKUP_FORMAT.md)

On the backup or restore results screen, choose **Export sanitized JSON** or **Export sanitized TEXT** and select a folder. Reports use item numbers in queue order and include outcomes, counts, reasons and retry guidance. Device identifiers, original names, paths and raw diagnostic text stay out of the export.

## Restore a directory backup

1. Choose **Restore** from Overview or the sidebar and inspect the intended target device. Check its connection ID and Android user in the wizard.
2. Open the snapshot folder containing `manifest.json`. Expand categories and select individual apps, public files and directories, or use **Select all** for a category. Search and sort the list, then choose **Check compatibility**. Each app includes its full APK set. The restore list uses portable labels and icons when available, with APK parsing or generic artwork for older snapshots. Check package IDs before confirming. Files go into the corresponding public folder of the target profile.
3. Review each decision and the required local staging space. Use **Choose staging directory** if the system temporary volume has insufficient space. An existing file can be skipped, replaced or saved alongside the original with a `.restored` suffix when that name is available. Installed apps default to **Skip**. Review identifies identical, newer, incompatible and differently signed packages.
4. Choose **Confirm restore** to verify the staged payloads and write the selected items. The shared execution queue shows live status, diagnostics and verified or skipped items. Personal-file modification times are restored where supported. If the device disconnects or the operation stops, inspect the target and review again before continuing. A completed installation or file replacement persists after cancellation.

## Project guide

- [Architecture and dependency boundaries](docs/ARCHITECTURE.md)
- [Implementation status and test evidence](docs/IMPLEMENTATION_STATUS.md)
- [Platform and device coverage](docs/COMPATIBILITY.md)
- [Security and privacy](docs/SECURITY.md)
- [Dependency and vulnerability audit](docs/DEPENDENCY_AUDIT.md)
- [Backup format status](docs/BACKUP_FORMAT.md)

Original source uses the Apache License 2.0. The desktop includes the regular, medium and bold Roboto TrueType faces, copyright Google Inc., under Apache License 2.0. Android Platform Tools are distributed separately by Google. [License](LICENSE) · [Roboto source](https://github.com/googlefonts/roboto-2) · [Bundled font license](desktop-app/src/main/resources/fonts/LICENSE.txt)
