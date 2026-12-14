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
    if (legacy.out.contains("mCurrentUser=")) {
        if (legacy.exit != 0) return null
        return Regex("""(?m)^\s*mCurrentUser=(\d+)\s*$""").findAll(legacy.out)
            .map { it.groupValues[1] }.distinct().singleOrNull()?.toIntOrNull()
    }
    // Lollipop's activity dump can omit the active ID. Only consume the service's
    // explicit current-user attribute, never an owner name or a running-user list.
    val state = shell(listOf("dumpsys", "accessibility"))
    if (state.exit != 0) return null
    return Regex("""(?m)^[ \t]*User state\[attributes:\{id=(\d+), currentUser=true,""")
        .findAll(state.out).singleOrNull()?.groupValues?.get(1)?.toIntOrNull()
}

fun Int?.allowsLegacyQueries(enabled: Boolean): Boolean = enabled && this != null && this in 1..23

internal val legacyStorageRoots = setOf("/mnt/sdcard", "/storage/sdcard0", "/storage/sdcard", "/sdcard")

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

/** Unscoped primary storage on multi-user releases needs positive single-owner evidence. */
internal suspend fun legacyPrimary(api: Int, shell: suspend (List<String>) -> Reply): String? {
    val root = resolveDevicePath("'/sdcard'", true, shell)
    if (root !in legacyStorageRoots) return null
    if (api in 8..16) return root
    if (api !in 17..22 || shell(listOf("pm", "get-max-users")).checked() != "Maximum supported users: 1")
        return null
    val users = shell(listOf("pm", "list", "users")).checked()
    if (!Regex("""Users:\s+UserInfo\{0:[^\r\n{}]+} running""").matches(users)) return null
    val mounts = shell(listOf("dumpsys", "mount")).checked()
    val primary = mounts.split(Regex("""(?m)^\s*StorageVolume:\s*$""")).drop(1)
        .map { it.substringBefore("Current state:").trim().split(Regex("""\s+""")) }
        .singleOrNull { "mPrimary=true" in it } ?: return null
    return root.takeIf {
        primary.filter { it.startsWith("mPath=") } == listOf("mPath=$root") &&
            primary.filter { it.startsWith("mState=") } == listOf("mState=mounted") &&
            "mOwner=null" in primary
    }
}
