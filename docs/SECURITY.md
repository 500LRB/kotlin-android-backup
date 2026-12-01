# Security and privacy

USB debugging authorization and modern wireless pairing are controlled by Android and the official ADB server. Selecting a device permits read-only inspection. Unauthorized, offline, recovery, sideload and ambiguous connections cannot start inspection. Reconnection requires a fresh selection after an observed session loss.

The default shell identity probe reads `id -u` and checks whether the shell can find `su`. A discovered executable means approval is still untested. Explicit, one-inspection consent allows the fixed `su -c id` probe on the selected transport and current profile. The bridge accepts root only on a successful root identity result. Denial or timeout ends the attempt. The app implements no privileged data provider.

Backup commands validate package IDs and numeric user IDs, quote device paths for the remote shell and check canonical paths during review. The host runner launches a selected executable directly. Numeric IPv4 and bracketed IPv6 endpoints require a port. Pairing codes are masked, passed over stdin and cleared from the input field on submission. The application stores preferences locally. Device lists, reports and pairing codes are excluded from preference files. The OS clipboard may retain a report after the user copies it.

ADB controls server startup, device authorizations and its own host keys. The application never issues a server kill, enables USB-assisted TCP/IP or writes device settings. Connecting a paired endpoint and pairing are explicit host actions. The official download link opens in the user’s browser. Use trusted local executables and trusted networks.

Device output is bounded and parsed as data. Backups contain unencrypted personal files and original Android paths. Use a destination controlled by the owner. The backup provider uses ordinary authorized ADB. Errors shown by the UI use sanitized descriptions. Restore stages selected payloads in a temporary host directory and checks their hashes before target writes. APK sets require verifiable signatures, matching package and version, and consistent split identities. Cross-signer updates and downgrades are blocked. Public file destinations are limited to the target profile’s supported public folders. Temporary local copies are removed when execution unwinds. An abrupt host exit or disconnect can leave temporary data. Archive imports and encryption are deferred.

See the [dependency audit](DEPENDENCY_AUDIT.md) for dependency versions, resolved CVEs and remaining CI advisories.
