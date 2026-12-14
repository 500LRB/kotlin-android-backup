package local.androidbackup.backup

import java.nio.file.Path
import java.nio.file.Files
import local.androidbackup.device.legacyPrimary
import local.androidbackup.device.legacyStorageRoots
import local.androidbackup.adb.*
import local.androidbackup.core.DeviceSession
import local.androidbackup.device.readCurrentUser
import local.androidbackup.device.resolveDevicePath

data class Choice(val id: String, val category: String, val directory: Boolean = false)

data class FileInfo(val path: String, val size: Long, val modifiedSeconds: Long?)

data class ItemInfo(
    val files: List<FileInfo>,
    val version: String?,
    val versionName: String?,
    val splitNames: List<String>?,
    val primaryAbi: String?,
    val directories: List<String>,
    val skippedUnsafePaths: Int = 0,
) {
    val size: Long
        get() = files.sumOf { it.size }
}

data class Part(
    val path: String,
    val size: Long,
    val hash: String,
    val modifiedSeconds: Long? = null,
)

data class Capture(
    val choice: Choice,
    val parts: List<Part>,
    val version: String? = null,
    val versionName: String? = null,
    val splitNames: List<String>? = null,
    val primaryAbi: String? = null,
    val directories: List<String> = emptyList(),
    val skippedUnsafePaths: Int = 0,
)

private data class SharedEntries(val choices: List<Choice>, val skippedUnsafePaths: Int)

class BackupSource(
    val session: DeviceSession,
    val user: Int,
    private val installation: Installation,
    private val runner: CommandRunner,
    private val experimentalLegacyProfile: Boolean = false,
    private val allowLargeBackups: Boolean = false,
    private val api: Int? = null,
    legacyRoot: String? = null,
    val exclusions: Exclusions = Exclusions(emptyList()),
) {
    init {
        require(user >= 0)
    }

    private val prefix = listOf("-t", session.transportId.toString())

    private suspend fun host(args: List<String>, timeout: Long = 15000) =
        runner.execute(Command(installation.path, args, timeoutMs = timeout)).checked()

    private suspend fun shell(vararg args: String) = host(prefix + "shell" + args)

    private suspend fun canonical(quotedPath: String) =
        resolveDevicePath(quotedPath, experimentalLegacyProfile) { args ->
            runner.execute(Command(installation.path, prefix + "shell" + args))
        }

    // Never remove --user on multi-user Android, even if a vendor pm rejects it.
    private val ownerOnly = experimentalLegacyProfile && api in 8..16 && user == 0
    internal val userArguments = if (ownerOnly) emptyList() else listOf("--user", user.toString())
    internal val root = legacyRoot?.takeIf { experimentalLegacyProfile && user == 0 && api in 8..22 && it in legacyStorageRoots }
        ?: "/storage/emulated/$user"
    val folders = publicFolders

    private suspend fun volumes(): Set<String> {
        val mounted = mountedVolumes(shell("dumpsys", "mount"), user)
        require(mounted.isNotEmpty()) { "No mounted public volume confirmed for Android user $user." }
        return mounted
    }

    private fun excluded(path: String) = exclusions.excludes(
        if (path.startsWith("$root/")) path.removePrefix("$root/")
        else path.removePrefix("/storage/").substringAfter('/')
    )

    suspend fun validate() {
        if (api != null && api < 23 && (!experimentalLegacyProfile || api < 8))
            throw AdbFailure("Experimental Android support is required (API 8+).")
        if (
            !parseInventory(host(listOf("devices", "-l"))).contains(session) ||
                host(prefix + "get-serialno") != session.serial ||
                readCurrentUser(experimentalLegacyProfile) { args ->
                    runner.execute(Command(installation.path, prefix + "shell" + args))
                } != user
        )
            throw SessionLost()
    }

    internal suspend fun validateStorage() {
        if (root !in legacyStorageRoots || ownerOnly) return
        val current = legacyPrimary(requireNotNull(api)) { args ->
            runner.execute(Command(installation.path, prefix + "shell" + args))
        }
        require(current == root) { "Legacy primary storage is unavailable or its owner changed." }
    }

    suspend fun inventory(category: String): List<Choice> {
        validate()
        if (category == REMOVABLE) {
            val choices = mutableListOf<Choice>()
            for (uuid in volumes()) {
                val volume = "/storage/$uuid"
                require(canonical(quote(volume)) == volume) { "Unsafe removable storage mount." }
                for (folder in folders) {
                    val dir = "$volume/$folder"
                    if (excluded(dir)) continue
                    val exists = shell("if [ -d ${quote(dir)} ]; then echo dir; else echo missing; fi")
                    require(exists in setOf("dir", "missing")) { "Unknown removable directory state." }
                    if (exists == "dir") choices += sharedEntries(dir, category).choices
                    require(choices.size <= 200_000) { "Removable storage listing exceeds 200,000 entries." }
                }
            }
            validate()
            return choices
        }
        if (category in folders) {
            validateStorage()
            val dir = "$root/$category"
            return if (excluded(dir)) emptyList() else sharedEntries(dir, category).choices
        }
        val flag =
            when (category) {
                "User apps" -> "-3"
                "System apps" -> "-s"
                else -> error("Unknown category")
            }
        return shell("pm", "list", "packages", flag, *userArguments.toTypedArray())
            .lineSequence()
            .filter(String::isNotBlank)
            .map {
                require(it.startsWith("package:"))
                Choice(it.removePrefix("package:").also(::checkPackage), category)
            }
            .distinct()
            .sortedBy { it.id }
            .toList()
    }

    private suspend fun sharedEntries(dir: String, category: String): SharedEntries {
        val entries = mutableListOf<Choice>()
        var skipped = 0
        val q = quote(dir)
        if (canonical(q) != dir) throw AdbFailure("Selected folder is unavailable or is a link.")
        for (kind in listOf("d", "f")) {
            val toolbox = experimentalLegacyProfile && api in 8..22
            val args = if (toolbox) listOf("exec-out", "sh", "-c", legacyListing, "sh", dir, kind)
                else listOf("shell", "find", q, "-type", kind, "-print0")
            val reply = try {
                runner.execute(Command(installation.path, prefix + args, timeoutMs = 60_000,
                    stdoutLimit = listingLimit(allowLargeBackups), strictStdoutUtf8 = true))
            } catch (_: OutputLimitExceeded) {
                throw AdbFailure(if (allowLargeBackups) "Folder listing exceeds the ADB output limit. Select a smaller folder."
                    else "Folder listing exceeds the ADB output limit. Enable Allow large backups or select a smaller folder.")
            }
            reply.checked()
            val listing = if (toolbox) {
                require(reply.out.endsWith("ok")) { "Cannot confirm a complete legacy folder listing." }
                reply.out.dropLast(2)
            } else reply.out
            if (listing.isNotEmpty() && !listing.endsWith('\u0000'))
                throw AdbFailure("Incomplete file listing.")
            for (path in listing.splitToSequence('\u0000').filter(String::isNotEmpty)) {
                require(path == dir || path.startsWith("$dir/")) {
                    "Unexpected path outside the selected folder."
                }
                if (path.split('/').any { it.startsWith('.') || it.equals("cache", true) }) continue
                if (!safePath(path)) {
                    skipped++
                    continue
                }
                if (excluded(path)) continue
                entries += Choice(path, category, kind == "d")
                require(entries.size <= 200_000) { "File listing exceeds 200,000 entries. Select a smaller folder." }
            }
        }
        return SharedEntries(entries.sortedBy { it.id }, skipped)
    }

    suspend fun describe(item: Choice): ItemInfo {
        validate()
        val paths: List<String>
        var version: String? = null
        var name: String? = null
        var splits: List<String>? = null
        var abi: String? = null
        var directories = emptyList<String>()
        var skipped = 0
        if (item.category in folders || item.category == REMOVABLE) {
            if (item.category == REMOVABLE) {
                val volume = removableVolume(item.id)
                require(volume in volumes()) { "Selected volume is no longer mounted for this user." }
                require(item.directory || item.id.removePrefix("/storage/$volume/").contains('/'))
            } else require(
                item.id == "$root/${item.category}" || item.id.startsWith("$root/${item.category}/")
            )
            require(
                item.id.split('/').none { it.startsWith('.') || it.equals("cache", true) } &&
                    safePath(item.id)
            )
            if (item.category != REMOVABLE) validateStorage()
            require(!excluded(item.id)) { "Selected item is excluded by the current patterns." }
            if (item.directory) {
                val entries = sharedEntries(item.id, item.category)
                skipped = entries.skippedUnsafePaths
                directories = entries.choices.filter { it.directory }.map { it.id }
                require(item.id in directories) { "Selected folder changed." }
                paths = entries.choices.filterNot { it.directory }.map { it.id }
            } else paths = listOf(item.id)
        } else {
            require(item.category in setOf("User apps", "System apps"))
            checkPackage(item.id)
            val query = runner.execute(Command(installation.path,
                prefix + listOf("shell", "pm", "path") + userArguments + item.id, timeoutMs = 15_000))
            val metadata = shell("dumpsys", "package", item.id)
            val output = query.out.trim()
            paths = if (experimentalLegacyProfile && api != null && api in 8..22 &&
                (query.exit != 0 || !output.startsWith("package:"))) {
                val listing = shell("pm", "list", "packages", "-f", *userArguments.toTypedArray(), item.id)
                listOf(legacyPackagePath(listing, item.id, user, metadata, api))
            } else {
                query.checked()
                output.lines().map {
                    require(it.startsWith("package:") && it.endsWith(".apk")) {
                        "Incomplete APK path listing for ${item.id}"
                    }
                    it.removePrefix("package:")
                }
            }
            require(paths.distinct().size == paths.size && paths.isNotEmpty())
            if (experimentalLegacyProfile && api in 8..20)
                require(paths.size == 1) { "Unexpected split APKs on a pre-Lollipop device." }
            val codeRoots =
                listOf(
                    "/data/app/",
                    "/system/",
                    "/system_ext/",
                    "/product/",
                    "/vendor/",
                    "/odm/",
                    "/oem/",
                    "/apex/",
                )
            require(
                paths.all { path ->
                    codeRoots.any(path::startsWith) ||
                        Regex("""/mnt/expand/[A-Za-z0-9-]+/app/.+""").matches(path)
                }
            ) {
                "Package manager reported an unrecognized APK installation location."
            }
            fun field(key: String) =
                metadata
                    .lineSequence()
                    .map(String::trim)
                    .firstOrNull { it.startsWith("$key=") }
                    ?.substringAfter('=')
                    ?.takeIf { it != "null" && it.isNotBlank() }
            name = field("versionName")
            abi = field("primaryCpuAbi")
            splits = field("splits")?.removeSurrounding("[", "]")?.split(",")?.map(String::trim)
            if (experimentalLegacyProfile && api in 21..22) {
                require(splits != null && "base" in splits && splits.distinct().size == splits.size) {
                    "Cannot confirm the complete split APK set."
                }
            }
            require(splits == null || splits.size == paths.size) {
                "Package manager reported missing APK components."
            }
            version = Regex("""(?m)^\s*versionCode=(\d+)""").find(metadata)?.groupValues?.get(1)
        }
        require(paths.all(::safePath) && paths.distinct().size == paths.size) { "Invalid source paths." }
        val files = paths.sorted().chunked(32).flatMap { batch ->
            val stats = if (batch.size > 1 && !experimentalLegacyProfile)
                readBatch(batch, "stat -c '%s %Y' \"\$p\"", 60_000)
            else batch.map { path ->
                val q = quote(path)
                if (canonical(q) != path)
                    throw AdbFailure("Source is a link or cannot be resolved: $path")
                if (experimentalLegacyProfile) {
                    require(shell("[ -f $q ] && echo regular") == "regular") { "Cannot verify regular file." }
                    legacyStat(path)
                } else {
                    shell("test", "-f", q)
                    shell("stat", "-c", "'%s %Y'", q)
                }
            }
            batch.zip(stats) { path, line ->
                val stat = line.split(' ')
                val size = stat.first().toLongOrNull()?.takeIf { it >= 0 }
                    ?: throw AdbFailure("Unknown source size.")
                FileInfo(path, size, stat.getOrNull(1)?.toLongOrNull())
            }
        }
        return ItemInfo(files, version, name, splits, abi, directories, skipped)
    }

    suspend fun inspect(item: Choice): Capture {
        val info = describe(item)
        val parts = info.files.chunked(32).flatMap { batch ->
            // Large individual files keep their own timeout and progress position.
            if (batch.size > 1 && !experimentalLegacyProfile && batch.all { it.size <= 16L * 1024 * 1024 }) {
                batch.zip(readBatch(batch.map { it.path }, "sha256sum < \"\$p\"", 600_000), ::part)
            } else batch.map { file ->
                part(file, sourceDigest(file.path, file.size))
            }
        }
        validate()
        return Capture(
            item,
            parts,
            info.version,
            info.versionName,
            info.splitNames,
            info.primaryAbi,
            info.directories,
            info.skippedUnsafePaths,
        )
    }

    /** A hint must not trigger a host readback of the APK just to check a cache hit. */
    suspend fun previewDigest(file: FileInfo): String? {
        validate()
        require(safePath(file.path))
        val path = quote(file.path)
        if (canonical(path) != file.path) return null
        val reply = runner.execute(Command(installation.path, prefix + listOf("shell", "sha256sum", "<", path), timeoutMs = 30_000))
        return reply.out.trim().substringBefore(' ').takeIf { reply.exit == 0 && it.matches(Regex("[0-9a-f]{64}")) }
    }

    private suspend fun legacyStat(path: String): String {
        val q = quote(path)
        suspend fun probe(vararg args: String) =
            runner.execute(Command(installation.path, prefix + "shell" + args)).takeIf { it.exit == 0 }?.out
        probe("stat", "-c", "'%s %Y'", q)?.trim()?.takeIf { it.matches(Regex("[0-9]+ -?[0-9]+")) }?.let { return it }
        probe("wc", "-c", "<", q)?.trim()?.takeIf { it.toLongOrNull() != null }?.let { return it }
        return probe("ls", "-ln", q)?.let { toolboxSize(it, path) }
            ?: throw AdbFailure("Cannot confirm file size with stat, wc or numeric toolbox ls.")
    }

    internal suspend fun sourceDigest(path: String, size: Long? = null): String {
        require(safePath(path))
        val command = prefix + listOf("shell", "sha256sum", "<", quote(path))
        if (!experimentalLegacyProfile) return host(command, 600_000).substringBefore(' ')
        val reply = runner.execute(Command(installation.path, command, timeoutMs = 600_000))
        val hash = reply.out.trim().substringBefore(' ')
        if (reply.exit == 0 && hash.matches(Regex("[0-9a-f]{64}"))) return hash

        return readbackDigest(path, size)
    }

    internal suspend fun readbackDigest(path: String, size: Long? = null): String {
        require(experimentalLegacyProfile && safePath(path))
        // A separate, size-bounded read replaces the missing device digest. Never
        // derive the expected hash from the staged backup or the push source.
        validate()
        require(canonical(quote(path)) == path) { "Unsafe legacy readback path." }
        val length = size ?: legacyStat(path).substringBefore(' ').toLongOrNull()
        require(length != null && length in 0..MAX_READBACK) { "Legacy SHA-256 readback needs a known size up to 256 MiB." }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val temp = Files.createTempFile("legacy-readback-", ".tmp")
            try {
                transfer(path, length, temp) {}
                require(Files.size(temp) == length) { "Incomplete legacy readback." }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                Files.newInputStream(temp).use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                validate()
                java.util.HexFormat.of().formatHex(digest.digest())
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun part(file: FileInfo, output: String): Part {
        val digest = output.substringBefore(' ')
        require(digest.matches(Regex("[0-9a-f]{64}"))) { "Source SHA-256 unavailable." }
        return Part(file.path, file.size, digest, file.modifiedSeconds)
    }

    // Use stdin to avoid host/ADB argument-length limits. Paths are shell-quoted literals.
    private suspend fun readBatch(paths: List<String>, command: String, timeoutMs: Long): List<String> {
        val script = buildString {
            append("set -e\nfor p in")
            for (path in paths) append(' ').append(quote(path))
            append("; do\n")
            append("actual=\$(realpath \"\$p\" && printf '\\001')\n")
            append("[ \"\$actual\" = \"\$(printf '%s\\n\\001' \"\$p\")\" ] || exit 1\n")
            append("[ -f \"\$p\" ] || exit 1\n")
            append(command).append("\ndone\n")
        }
        val lines = runner.execute(
            Command(installation.path, prefix + listOf("shell", "-T", "sh"), input = script, timeoutMs = timeoutMs)
        ).checked().lines()
        require(lines.size == paths.size) { "Incomplete ADB response while reading source files." }
        return lines
    }

    private fun safePath(path: String) = path.length <= 4096 && path.startsWith('/') &&
        path.none(Char::isISOControl) && path.drop(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

    /** One sequential copier per execution. Never carry validation across plans or retries. */
    fun batchCopier(): suspend (Part, Path, (Long) -> Unit) -> Unit = batchCopier(System::nanoTime)

    private class TransferBatch(val checkedAt: Long) {
        var remaining = 32
        var mounted: Set<String>? = null
    }

    internal fun batchCopier(clock: () -> Long): suspend (Part, Path, (Long) -> Unit) -> Unit {
        var batch: TransferBatch? = null
        return { part, file, progress ->
            if (experimentalLegacyProfile) copy(part, file, progress)
            else {
                // Only retain a window after a successful transfer. A failed validation,
                // mount lookup or stream (including cancellation) always drops both checks.
                val previous = batch
                batch = null
                val current = if (previous == null || previous.remaining == 0 ||
                    clock() - previous.checkedAt >= 2_000_000_000L) {
                    validate()
                    TransferBatch(clock())
                } else previous
                transfer(part.path, part.size, file, batch = current, progress = progress)
                current.remaining--
                batch = current
            }
        }
    }

    suspend fun copy(part: Part, file: Path, progress: (Long) -> Unit) =
        transfer(part.path, part.size, file, progress = progress)

    suspend fun copyPreview(file: FileInfo, destination: Path) =
        transfer(file.path, file.size, destination, timeoutMs = 30_000) {}

    private suspend fun transfer(
        path: String,
        size: Long,
        file: Path,
        timeoutMs: Long = 900_000,
        batch: TransferBatch? = null,
        progress: (Long) -> Unit,
    ) {
        require(safePath(path) && size >= 0)
        if (batch == null) validate()
        if (path.startsWith("$root/")) validateStorage()
        if (path.startsWith("/storage/") && !path.startsWith("$root/")) {
            val volume = removableVolume(path)
            val mounted = batch?.mounted ?: volumes().also { batch?.mounted = it }
            require(volume in mounted) { "Volume is no longer mounted for this profile." }
        }
        if (experimentalLegacyProfile) {
            require(canonical(quote(path)) == path) { "Unsafe legacy transfer path." }
            require(shell("[ -f ${quote(path)} ] && echo regular") == "regular")
        }
        runner
            .execute(
                Command(
                    installation.path,
                    // ADB exec-out escapes arguments after the command on the host.
                    if (experimentalLegacyProfile) prefix + listOf("exec-out", "sh", "-c",
                        legacyRead, "sh", path)
                    else prefix + listOf("exec-out", "sh", "-c", checkedRead, "sh", user.toString(), path),
                    timeoutMs = timeoutMs,
                    transfer = FileTransfer(file, size, "ok", progress),
                )
            )
            .checked()
    }

    private fun checkPackage(id: String) {
        require(id.matches(Regex("[A-Za-z][A-Za-z0-9_.]*")))
    }

    private fun quote(path: String) = "'" + path.replace("'", "'\\''") + "'"
}

// exec-out can merge diagnostics into stdout and may lose the remote exit code.
// Pass the user and path as literal positional arguments. The sentinel after readlink
// preserves trailing newlines. The host requires the trailer even for empty files.
internal val checkedRead = """
    exec 2>/dev/null
    [ "${'$'}(am get-current-user)" = "${'$'}1" ] || exit 20
    p=${'$'}2
    [ -f "${'$'}p" ] || exit 21
    {
        actual=${'$'}(readlink /proc/self/fd/3 && printf .) || exit 22
        [ "${'$'}actual" = "${'$'}(printf '%s\n.' "${'$'}p")" ] || exit 23
        [ -f /proc/self/fd/3 ] || exit 24
        cat <&3 && printf ok
    } 3< "${'$'}p"
""".trimIndent()
