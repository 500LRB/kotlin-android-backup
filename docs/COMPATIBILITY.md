# Compatibility

| Environment | Evidence |
| --- | --- |
| Debian 13 x86-64, Temurin 21.0.13, X11 | Gradle 9.9.3 build and JVM tests passed. The executable fat JAR and application extracted from the amd64 DEB both opened their windows on a virtual display. |
| Android Platform Tools 37.0.3 for Linux | Validated ADB 1.0.41 and the revision. The real server started and returned an empty device list. |
| Windows 10/11 x86-64 | Targeted. The Windows x64 Skiko runtime JAR resolved on Linux. The CI job is configured to build, test and upload the MSI and executable fat JAR. Windows execution and MSI packaging await a hosted runner. |
| Other desktop distributions and CPU architectures | No test results in this session. |
| Android API 23 through current | Product target. Device behavior in this session was exercised with synthetic fixtures. No physical phone or emulator was attached. |

The managed installer was exercised with Google’s stable 37.0.3 Linux and Windows ZIPs. Both matched the stable repository checksums and extracted on Linux. Only Linux ADB was executed (version query). The download used curl. The complete in-app HTTPS flow and Windows runtime remain untested. To repeat the archive test, set ANDROID_BACKUP_TOOLS_FIXTURES to a folder containing both official ZIPs with their original names and rerun the tests.

No reproducible device, Android version and operation results were available for the Pixel, Samsung or Windows examples in #32. Record the host and Android versions, device, transport, exercised operations and outcomes when designated tests are available.

## Feature coverage

| Operation | Current scope |
| --- | --- |
| USB and device status | Reads ADB’s roster. Unknown transport stays unknown. Host USB permissions, OEM drivers and OS approval may be required. |
| Wireless debugging | Android 11+ manual pairing and separate connection ports. On-demand mDNS uses services exposed by the installed ADB. Numeric IP endpoints only. USB-assisted TCP/IP requires an inspected, authorized USB target and trusted-network consent. Saved endpoints require manual connection. Both were tested with fixtures. |
| Read-only metadata | Queries selected transport and current user. Unavailable OEM fields display as unknown. Exposes package count, visible user IDs and accessible filesystem statistics. |
| Existing root | Shell UID, optional bounded approval probe, denial, unavailable and unknown states. Hardware behavior and root-manager variations await testing. |
| Device report | Standard ADB observations can be copied to the clipboard. Restoring a report is unavailable. |
| APKs, private app data and contacts | Separate backup and restore availability are shown. Signed APKs and complete split sets can be restored from directory snapshots. Private app data and contacts providers are pending. Changing the non-root preference cannot enable an absent provider. |
| Companion | Planned. Installation and presence checks are unavailable in this build. |

The first hardware validation should cover authorized and unauthorized USB devices together, disconnect/reconnect during inspection, and pairing followed by connection on an Android 11+ device.

## Backup limits

The standard backup path requires profile-scoped package-manager queries and shell utilities including realpath, stat, find with NUL-delimited output and sha256sum. Support varies by device. Public sources are DCIM, Pictures, Movies, Music, Download and Documents under the inspected user's emulated storage. Failed or oversized listings stop the query. The same six folders are available on removable volumes when dumpsys mount identifies a mounted PUBLIC volume, confirmed mount user, matching UUID and path. Adopted private storage, ambiguous mounts and protected files are excluded. Only synthetic mount output has been tested. Tests cover the desktop UI, synthetic device responses and real temporary files on Linux. Physical devices, Windows execution, power loss and network-mounted destinations await validation.

Directory restore requires ordinary authorized ADB, the inspected current profile, and package-manager or public-storage access for the selected items. Fixture tests on Linux cover cross-profile file mapping, signed split installation, empty folders and SHA-256 readback. Physical-device installation, OEM storage behavior and Windows restore execution await validation.

## Experimental legacy Android

Enable **Experimental legacy Android support** in Settings for best-effort directory operations on API 8–22. Android 6.0 retains its normal path with the option off. Older devices are untested on hardware and success is not guaranteed. The following checks can block individual operations.

- **Identity and storage.** ADB must identify the selected transport and the active Android user. Older systems can report the current user explicitly through the activity or accessibility service. A list of running users alone is insufficient. Without an active ID both workflows stop, including on many pre-4.2 builds. Older ABI properties and `readlink -f` can substitute for missing modern queries.
- **Primary storage.** User 0 can use an exact canonical `/sdcard`, `/mnt/sdcard`, `/storage/sdcard0` or `/storage/sdcard` root. On API 17–22 this also requires a one-user limit, only the running owner in the user list and a mounted primary volume at that path. Otherwise only the profile-specific emulated path is considered. Primary storage checks are separate from removable-volume discovery.
- **Browsing.** NUL-delimited `find` or a bounded Android shell walk with `print` is required. The walk omits links, hidden names and cache folders and stops at 64 levels. Truncated output fails the listing. If `stat` fails, `wc` or a recognized numeric toolbox `ls -ln` row can supply size without a timestamp.
- **Integrity.** Without device SHA-256 the host can independently read back up to 256 MiB per file. This needs binary-safe ADB streaming, a known length and space for an unencrypted temporary file. Short, overlong or unframed transfers fail. Full backup can require three reads. Restore checks both staged and final bytes. The original modification time may be unavailable.
- **Conflicts.** File restore requires advertised no-clobber move support or an interactive move with input closed to refuse overwrite. Replacement still requires approval and a fresh check of the previous contents.
- **Packages.** Only a confirmed owner on API 8–16 can omit profile flags. If the scoped APK path command fails, a unique exact package listing and installation evidence for the selected user are required on multi-user releases. On API 21–22 that fallback also requires an explicit base-only split list. Installation needs compatible SDK, ABI, signatures and command-specific package-manager support. Split installation requires API 21+ and session commands. Unsupported items can be skipped. Android enforces its installation policy.

Simulated tests cover an API 8 style read, an API 19 restore and API 22 toolbox responses, including changed profiles, ambiguous mounts, failed verification and destination races. No Android version or OEM is certified by these tests.
