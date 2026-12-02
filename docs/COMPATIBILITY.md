# Compatibility

| Environment | Evidence |
| --- | --- |
| Debian 13 x86-64, Temurin 21.0.13, X11 | Gradle 9.9.3 build and JVM tests passed. The executable fat JAR and application extracted from the amd64 DEB both opened their windows on a virtual display. |
| Android Platform Tools 37.0.3 for Linux | Validated ADB 1.0.41 and the revision. The real server started and returned an empty device list. |
| Windows 10/11 x86-64 | Targeted. The Windows x64 Skiko runtime JAR resolved on Linux. The CI job is configured to build, test and upload the MSI and executable fat JAR. Windows execution and MSI packaging await a hosted runner. |
| Other desktop distributions and CPU architectures | No test results in this session. |
| Android API 23 through current | Product target. Device behavior in this session was exercised with synthetic fixtures. No physical phone or emulator was attached. |

## Feature coverage

| Operation | Current scope |
| --- | --- |
| USB and device status | Reads ADB’s roster. Unknown transport stays unknown. Host USB permissions, OEM drivers and OS approval may be required. |
| Wireless debugging | Android 11+ manual pairing and separate connection ports. On-demand mDNS uses services exposed by the installed ADB. Numeric IP endpoints only. Legacy USB-assisted TCP/IP and saved endpoints are pending. |
| Read-only metadata | Queries selected transport and current user. Unavailable OEM fields display as unknown. Exposes package count, visible user IDs and accessible filesystem statistics. |
| Existing root | Shell UID, optional bounded approval probe, denial, unavailable and unknown states. Hardware behavior and root-manager variations await testing. |
| Device report | Standard ADB observations can be copied to the clipboard. Restoring a report is unavailable. |
| APKs, private app data and contacts | Separate backup and restore availability are shown. Signed APKs and complete split sets can be restored from directory snapshots. Private app data and contacts providers are pending. Changing the non-root preference cannot enable an absent provider. |
| Companion | Planned. Installation and presence checks are unavailable in this build. |

The first hardware validation should cover authorized and unauthorized USB devices together, disconnect/reconnect during inspection, and pairing followed by connection on an Android 11+ device.

## Backup limits

Backup requires profile-scoped package-manager queries and shell utilities including realpath, stat, find with NUL-delimited output and sha256sum. Support varies by device. Public sources are DCIM, Pictures, Movies, Music, Download and Documents under the inspected user's emulated storage. Failed or oversized listings stop the query. Other volumes and protected files are outside this provider. Tests cover the desktop UI, synthetic device responses and real temporary files on Linux. Physical devices, Windows execution, power loss and network-mounted destinations await validation.

Directory restore requires ordinary authorized ADB, the inspected current profile, and package-manager or public-storage access for the selected items. Fixture tests on Linux cover cross-profile file mapping, signed split installation, empty folders and SHA-256 readback. Physical-device installation, OEM storage behavior and Windows restore execution await validation.

## Experimental legacy Android

Settings offers an opt-in for Android 6.0 and earlier. Android 6.0 retains the standard path with the option off. The opt-in can use explicit current-user reports from the activity service, older ABI properties and `readlink -f` when `realpath` fails. An ambiguous profile still blocks directory operations. Missing provider commands or SHA-256 verification can also prevent an operation. Versions before 6.0 offer experimental inspection only. Legacy behavior is fixture-tested. Physical-device coverage is pending.
