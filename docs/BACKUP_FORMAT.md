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
| preview | Optional per-application object with a label, a thumbnail reference or both |
| signerCertificateSha256 | Relative APK filename mapped to signer certificate digests verified by Android’s apksig library. An empty list produces a warning. |
| sourceRecheck | `sha256` for a full final source recheck or `metadata-for-eligible-shared-files` when fast backup used a metadata-only final check. Older v1 manifests may omit this field. |
| result, warnings | Final classification and individual warnings |

Generated payload filenames use item and component indices to avoid host filename restrictions and case collisions. Resolve them relative to the manifest directory. Original Android paths are metadata. The directory importer validates the format version, relative object names, original public-folder scope, sizes and hashes before review.

Backup creation allows manifests up to 8 MiB by default or 32 MiB with **Allow large backups**. The setting also increases the stdout limit for each file and directory listing from 2 MiB to 16 MiB. Each folder listing is limited to 200,000 eligible entries. An overflow fails the listing. Current releases import manifests up to 32 MiB regardless of the setting. Older releases with an 8 MiB limit require an update for larger manifests.

## Removable storage

The v1 category `Removable storage` retains original paths under `/storage/<volume UUID>/<public folder>`. Import checks the UUID, public folder and selected subtree. Restore maps each to `<public folder>/Volume-<UUID>/…` on the target profile’s primary storage and applies normal conflict checks. No card write is attempted. Releases without this category cannot import snapshots that include removable files.

## Portable app previews

The optional `items[i].preview.label` is a nonblank string of at most 160 UTF-16 code units without control characters, directional overrides or isolates. The optional `thumbnail` object contains `file` (exactly `icon-i.png` using the zero-based manifest item index) and `size` in bytes. Older `sha256` thumbnail fields are ignored. Images are non-interlaced 8-bit RGBA PNGs with only IHDR, IDAT and IEND chunks, at most 48 × 48 pixels and 16 KiB each. The total image budget is 16 MiB. The writer may omit optional data to respect these and the manifest limits.

The writer verifies and forces thumbnails inside the atomic publication directory. They do not change the plan key, component counts or APK signatures. Import discards and counts previews with malformed references, links, missing files, size mismatches or unsupported images. PNG chunk and CRC validation still apply. Unavailable previews are omitted at creation. Earlier v1 snapshots remain readable. When no saved preview exists, Restore tries the original bounded APK parser and otherwise uses the package ID and generic icon. The label and artwork are untrusted display data. Restore still validates the APK identity, split set and signing certificates independently.

## Verification and recovery

Review records the component list, source sizes, available timestamps and source SHA-256 values. Execution streams each file into staging with a strict size cap, checks its local digest and verifies the publication copy. By default, it reads the source descriptions and hashes again before committing. Detected changes fail the operation. Applications can write between checks.

**Fast backup** keeps the initial device SHA-256 and every local payload check. For a shared-file selection with known modification times on every file, its final source check compares paths, sizes and modification times at one-second resolution. Changes that preserve size and timestamp can escape that final check. APKs and selections with unknown modification times use the full SHA-256 recheck. A backup that uses the metadata-only check is reported as **Completed with warnings**. Unsupported names such as those containing control characters are omitted from selected folders and reported as warnings.

Incomplete work lives in a hidden `.incomplete-<plan key>` directory within the destination. The journal records the operation ID, plan digest, overall status and counts at operation boundaries. The journal can also contain unencrypted selection names and paths (up to 2,048 selections and 255 KiB serialized). Committed journals omit them. **Interrupted backups** reads regular journals up to 256 KiB in matching non-link staging directories. It ignores committed jobs and displays unconfirmed publications separately. Checkpoint counts may lag staged files. They never establish integrity. For older or oversized selections, manually reselect the items to compare the plan. Retry always requires a fresh plan digest covering the connection serial, build fingerprint, profile and reviewed payload metadata, followed by user confirmation.

Each verified payload is moved into its numbered staging path atomically, which records completion independently of the journal. Retrying the same selection on the same device, profile and destination rehashes staged files before reuse. An unfinished file starts again at byte zero. The local plan lock serializes retries and allows them to reclaim abandoned temporary publication copies from that plan.

Publication requires an atomic rename on the destination filesystem. The engine probes hard links and budgets an extra copy of all payloads when links are unavailable, including reused files. The final `backup-UUID` directory represents the committed snapshot. Restore accepts a published v1 directory and preserves a personal file’s optional modification time where supported. A timestamp that cannot be preserved produces a warning after the file bytes are verified. Archive import and encryption are planned.

### Host power loss

The writer forces new verified files before their atomic staging rename, re-forces revalidated files on retry and forces each verified fallback copy. Hard links share the forced inode. Journal updates force the temporary file before atomic replacement and synchronize its directory. Staging directory updates are batched, so sudden interruption during transfer may require retransferring recent files. Reuse always requires a fresh hash check.

Before publication the writer forces the manifest and synchronizes the publication and staging directories. After atomic rename it synchronizes both parents and records the committed journal checkpoint before reporting success. A failure before rename leaves no published snapshot. A failure after rename leaves the visible snapshot and recovery files intact and reports unconfirmed completion. Verify the directory before relying on it. The manifest describes content verification and cannot attest to the outcome of later host flushes.

On Windows the JDK does not support opening directory channels for synchronization. File flushes and atomic publication still apply, with a durability warning. On Linux a failed directory flush fails the operation. These guarantees depend on the filesystem, server and storage hardware honoring flushes and atomic moves. Network shares, removable drives and volatile write caches may acknowledge writes before they are persistent. Use safe removal and independent copies.
