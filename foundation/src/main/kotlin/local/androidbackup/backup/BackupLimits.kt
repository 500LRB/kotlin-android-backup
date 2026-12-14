package local.androidbackup.backup

internal const val STANDARD_MANIFEST_BYTES = 8 * 1024 * 1024
internal const val MAX_MANIFEST_BYTES = 32 * 1024 * 1024

internal fun listingLimit(allowLargeBackups: Boolean) =
    (if (allowLargeBackups) 16 else 2) * 1024 * 1024

internal fun checkManifestDepth(json: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in json) when {
        escaped -> escaped = false
        quoted && c == '\\' -> escaped = true
        c == '"' -> quoted = !quoted
        !quoted && (c == '[' || c == '{') -> require(++depth <= 32) { "Manifest is nested too deeply." }
        !quoted && (c == ']' || c == '}') -> depth--
    }
}
