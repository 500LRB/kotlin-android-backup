# Directory backup format v1

A completed snapshot is a backup-UUID directory containing manifest.json and ordinary, uncompressed payload files. Copy the entire directory to move the snapshot. Store it on a volume suitable for unencrypted personal files.

| Manifest field | Meaning |
| --- | --- |
| formatVersion, backupId, createdAt | Integer schema version 1, random snapshot UUID and UTC commit time |
| device, user, provider | Inspected device metadata, numeric Android user and capture provider |
| encryption, compression | Both are recorded as none |
| items | Reviewed package, file or folder selections. Selecting a folder includes eligible descendants once. |
| directories, parts | Original directory paths, including empty folders, and captured files. Each part maps an Android path to a relative payload filename, byte count, optional modification time in Unix seconds and SHA-256. |
| versionCode, versionName, primaryAbi, splitNames | Package-manager metadata where available. APKs preserve their original bytes. Private app data is excluded. |
| signerCertificateSha256 | Relative APK filename mapped to signer certificate digests verified by Android’s apksig library. An empty list produces a warning. |
| sourceRecheck | `sha256` for a full final source recheck or `metadata-for-eligible-shared-files` when fast backup used a metadata-only final check. Older v1 manifests may omit this field. |
| result, warnings | Final classification and individual warnings |

Generated payload filenames use item and component indices to avoid host filename restrictions and case collisions. Resolve them relative to the manifest directory. Original Android paths are metadata. The directory importer validates the format version, relative object names, original public-folder scope, sizes and hashes before review.

Backup creation allows manifests up to 8 MiB by default or 32 MiB with **Allow large backups**. The setting also increases the stdout limit for each file and directory listing from 2 MiB to 16 MiB. Each folder listing is limited to 200,000 eligible entries. An overflow fails the listing. Current releases import manifests up to 32 MiB regardless of the setting. Older releases with an 8 MiB limit require an update for larger manifests.

## Verification and recovery

Review records the component list, source sizes, available timestamps and source SHA-256 values. Execution streams each file into staging with a strict size cap, checks its local digest and verifies the publication copy. By default, it reads the source descriptions and hashes again before committing. Detected changes fail the operation. Applications can write between checks.

**Fast backup** keeps the initial device SHA-256 and every local payload check. For a shared-file selection with known modification times on every file, its final source check compares paths, sizes and modification times at one-second resolution. Changes that preserve size and timestamp can escape that final check. APKs and selections with unknown modification times use the full SHA-256 recheck. A backup that uses the metadata-only check is reported as **Completed with warnings**. Unsupported names such as those containing control characters are omitted from selected folders and reported as warnings.

Incomplete work lives in a hidden `.incomplete-<plan key>` directory within the destination. The journal records the operation ID, plan digest, overall status and counts at operation boundaries. Each verified payload is moved into its numbered staging path atomically, which records completion independently of the journal. Retrying the same selection on the same device, profile and destination rehashes staged files before reuse. An unfinished file starts again at byte zero. The local plan lock serializes retries and allows them to reclaim abandoned temporary publication copies from that plan.

Publication requires an atomic rename on the destination filesystem. The engine probes hard links and budgets an extra copy of all payloads when links are unavailable, including reused files. The final `backup-UUID` directory represents the committed snapshot. Restore accepts a published v1 directory and preserves a personal file’s optional modification time where supported. A timestamp that cannot be preserved produces a warning after the file bytes are verified. Archive import and encryption are planned.
