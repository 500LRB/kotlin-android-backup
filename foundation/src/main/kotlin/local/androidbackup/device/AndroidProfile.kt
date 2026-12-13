package local.androidbackup.device

import local.androidbackup.adb.Reply

/** Accept only explicit current-user reports. A list of users cannot identify the active one. */
internal suspend fun readCurrentUser(
    experimentalLegacy: Boolean,
    shell: suspend (List<String>) -> Reply,
): Int? {
    val modern = shell(listOf("am", "get-current-user"))
    val reported = modern.out.trim()
    if (modern.exit == 0 && reported.isNotEmpty() && reported.all { it in '0'..'9' })
        reported.toIntOrNull()?.let { return it }
    if (!experimentalLegacy) return null
    val legacy = shell(listOf("dumpsys", "activity", "activities"))
    if (legacy.exit != 0) return null
    return Regex("""(?m)^\s*mCurrentUser=(\d+)\s*$""")
        .findAll(legacy.out)
        .map { it.groupValues[1] }
        .distinct()
        .singleOrNull()
        ?.toIntOrNull()
}

fun Int?.allowsLegacyQueries(enabled: Boolean): Boolean = enabled && this != null && this in 1..23

internal val legacyStorageRoots = setOf("/mnt/sdcard", "/storage/sdcard0", "/sdcard")

/** Keep the same exact canonical path check when older builds lack realpath. */
internal suspend fun resolveDevicePath(
    quotedPath: String,
    experimentalLegacy: Boolean,
    shell: suspend (List<String>) -> Reply,
): String {
    val primary = shell(listOf("realpath", quotedPath))
    if (!experimentalLegacy || (primary.exit == 0 && primary.out.startsWith("/"))) return primary.checked()
    return shell(listOf("readlink", "-f", quotedPath)).checked()
}
