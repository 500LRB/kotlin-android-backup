package local.androidbackup.backup

internal const val STANDARD_MANIFEST_BYTES = 8 * 1024 * 1024
internal const val MAX_MANIFEST_BYTES = 32 * 1024 * 1024

internal fun listingLimit(allowLargeBackups: Boolean) =
    (if (allowLargeBackups) 16 else 2) * 1024 * 1024
