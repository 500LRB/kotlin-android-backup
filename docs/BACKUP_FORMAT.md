# Backup format status

Milestone 1 reads device information and can copy a plain-text inspection report. This release creates no snapshots or manifests and accepts no backup imports. The copied report contains device metadata and can be read as ordinary text.

Milestone 2 will define the first versioned directory manifest alongside its writer, integrity checks and fixtures. The required format behavior is specified in sections 9 and 12 of the [product specification](../SPEC.md). Archive, encryption and incremental-storage formats belong to Milestone 4.
