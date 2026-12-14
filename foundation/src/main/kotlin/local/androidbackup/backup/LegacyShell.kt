package local.androidbackup.backup

internal const val MAX_READBACK = 256L * 1024 * 1024

// Old adbd can merge diagnostics into stdout and lose the exit code. Require
// exactly the declared length, the completion marker and EOF on the host.
internal const val legacyRead = """cat < "${'$'}1" 2>/dev/null && echo -n ok"""

// Toolbox lacks find and printf. Keep paths as positional arguments and
// require a complete NUL-delimited stream even for empty trees.
internal val legacyListing = """
    if command -v find >/dev/null 2>&1; then
        find "${'$'}1" -type "${'$'}2" -print0 && echo -n ok
        exit
    fi
    emit() {
        print -rn -- "${'$'}1" && print -n -- '\000' || exit 1
    }
    walk() {
        [ "${'$'}3" -lt 64 ] && [ -r "${'$'}1" ] && [ -x "${'$'}1" ] || exit 1
        [ "${'$'}2" != d ] || emit "${'$'}1"
        for p in "${'$'}1"/*; do
            [ ! -L "${'$'}p" ] || continue
            case "${'$'}p" in */[Cc][Aa][Cc][Hh][Ee]) continue ;; esac
            if [ -d "${'$'}p" ]; then
                walk "${'$'}p" "${'$'}2" "${'$'}((${'$'}3+1))" || exit 1
            elif [ -f "${'$'}p" ]; then
                [ "${'$'}2" != f ] || emit "${'$'}p"
            elif [ "${'$'}p" != "${'$'}1/*" ]; then
                exit 1
            fi
        done
        return 0
    }
    walk "${'$'}1" "${'$'}2" 0 && echo -n ok
""".trimIndent()

// Only the numeric toolbox format for one named regular file.
internal fun toolboxSize(line: String, path: String): String? {
    val row = Regex("""-[rwx-]{9} +\d+ +\d+ +(\d+) +\d{4}-\d\d-\d\d +\d\d:\d\d +(.+)""")
        .matchEntire(line.removeSuffix("\n").removeSuffix("\r")) ?: return null
    return row.groupValues[1].takeIf { row.groupValues[2] in listOf(path, path.substringAfterLast('/')) }
}

internal fun legacyPackagePath(output: String, id: String, user: Int, metadata: String, api: Int): String {
    val row = output.lines().singleOrNull { it.startsWith("package:") && it.endsWith(".apk=$id") }
    require(row != null && output.lines().all { it.startsWith("package:") }) {
        "Package manager cannot identify a unique APK for $id."
    }
    if (api >= 17) {
        require(Regex("""(?m)^\s*User $user:\s+installed=true\b""").containsMatchIn(metadata)) {
            "Package installation for user $user could not be confirmed."
        }
    }
    if (api >= 21) {
        require(metadata.lines().map { it.trim() }.filter { it.startsWith("splits=") } == listOf("splits=[base]")) {
            "Package manager cannot confirm the complete split APK set."
        }
    }
    return row.removePrefix("package:").removeSuffix("=$id")
}
