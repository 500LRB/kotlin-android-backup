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
| result, warnings | Final classification and individual warnings |

Generated payload filenames use item and component indices to avoid host filename restrictions and case collisions. Resolve them relative to the manifest directory. Original Android paths are metadata. The directory importer validates the format version, relative object names, original public-folder scope, sizes and hashes before review.

## Verification and recovery

Review records the component list, source sizes, available timestamps and source SHA-256 values. Execution streams each file into staging with a strict size cap, checks its local digest and verifies the publication copy. Before committing, it reads the source descriptions and hashes again. Changes fail the operation. These checks establish observed file integrity. Applications can write between checks.

Incomplete work lives in a hidden .incomplete-<plan key> directory within the destination. Its journal records operation ID, status and per-path progress. Retrying the same selection on the same device, profile and destination rehashes staged files before reuse. An unfinished file starts again at byte zero. A local lock serializes writers for the same plan. An abrupt process exit can leave temporary files or a hidden publication directory.

Publication requires an atomic rename on the destination filesystem. Only the final backup-UUID directory represents a committed snapshot. Restore accepts a published version 1 directory. Archive import and encryption are planned.
