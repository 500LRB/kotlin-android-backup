package local.androidbackup.backup

import java.nio.file.Path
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
)

class BackupSource(
    val session: DeviceSession,
    val user: Int,
    private val installation: Installation,
    private val runner: CommandRunner,
    private val experimentalLegacyProfile: Boolean = false,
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

    private val root = "/storage/emulated/$user"
    val folders = listOf("DCIM", "Pictures", "Movies", "Music", "Download", "Documents")

    suspend fun validate() {
        if (
            !parseInventory(host(listOf("devices", "-l"))).contains(session) ||
                host(prefix + "get-serialno") != session.serial ||
                readCurrentUser(experimentalLegacyProfile) { args ->
                    runner.execute(Command(installation.path, prefix + "shell" + args))
                } != user
        )
            throw SessionLost()
    }

    suspend fun inventory(category: String): List<Choice> {
        validate()
        if (category in folders) {
            val dir = "$root/$category"
            return sharedEntries(dir, category)
        }
        val flag =
            when (category) {
                "User apps" -> "-3"
                "System apps" -> "-s"
                else -> error("Unknown category")
            }
        return shell("pm", "list", "packages", flag, "--user", user.toString())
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

    private suspend fun sharedEntries(dir: String, category: String): List<Choice> {
        val entries = mutableListOf<Choice>()
        val q = quote(dir)
        if (canonical(q) != dir) throw AdbFailure("Selected folder is unavailable or is a link.")
        for (kind in listOf("d", "f")) {
            val args = listOf("shell", "find", q, "-type", kind, "-print0")
            val reply = runner.execute(Command(installation.path, prefix + args))
            reply.checked()
            if (reply.out.isNotEmpty() && !reply.out.endsWith('\u0000'))
                throw AdbFailure("Incomplete file listing.")
            for (path in reply.out.split('\u0000').filter(String::isNotEmpty)) {
                require(path == dir || path.startsWith("$dir/")) {
                    "Unexpected path outside the selected folder."
                }
                if (path.split('/').any { it.startsWith('.') || it.equals("cache", true) }) continue
                entries += Choice(path, category, kind == "d")
            }
        }
        return entries.sortedBy { it.id }
    }

    suspend fun describe(item: Choice): ItemInfo {
        validate()
        val paths: List<String>
        var version: String? = null
        var name: String? = null
        var splits: List<String>? = null
        var abi: String? = null
        var directories = emptyList<String>()
        if (item.category in folders) {
            require(
                item.id == "$root/${item.category}" || item.id.startsWith("$root/${item.category}/")
            )
            require(
                item.id.split('/').none { it.startsWith('.') || it.equals("cache", true) } &&
                    item.id.none(Char::isISOControl)
            )
            if (item.directory) {
                val entries = sharedEntries(item.id, item.category)
                directories = entries.filter { it.directory }.map { it.id }
                require(item.id in directories) { "Selected folder changed." }
                paths = entries.filterNot { it.directory }.map { it.id }
            } else paths = listOf(item.id)
        } else {
            checkPackage(item.id)
            val output = shell("pm", "path", "--user", user.toString(), item.id)
            paths =
                output.lines().map {
                    require(it.startsWith("package:") && it.endsWith(".apk")) {
                        "Incomplete APK path listing for ${item.id}"
                    }
                    it.removePrefix("package:")
                }
            require(paths.distinct().size == paths.size && paths.isNotEmpty())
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
            val metadata = shell("dumpsys", "package", item.id)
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
            require(splits == null || splits.size == paths.size) {
                "Package manager reported missing APK components."
            }
            version = Regex("""(?m)^\s*versionCode=(\d+)""").find(metadata)?.groupValues?.get(1)
        }
        return ItemInfo(
            paths.sorted().map { path ->
                require(
                    path.startsWith("/") &&
                        path.split('/').none { it == ".." || it == "." } &&
                        path.none(Char::isISOControl)
                )
                val q = quote(path)
                if (canonical(q) != path)
                    throw AdbFailure("Source is a link or cannot be resolved: $path")
                shell("test", "-f", q)
                val stat = shell("stat", "-c", "'%s %Y'", q).split(" ")
                val size =
                    stat.first().toLongOrNull()?.takeIf { it >= 0 }
                        ?: throw AdbFailure("Unknown source size.")
                FileInfo(path, size, stat.getOrNull(1)?.toLongOrNull())
            },
            version,
            name,
            splits,
            abi,
            directories,
        )
    }

    suspend fun inspect(item: Choice): Capture {
        val info = describe(item)
        val parts =
            info.files.map { file ->
                val q = quote(file.path)
                val digest =
                    host(prefix + listOf("shell", "sha256sum", "<", q), 600_000)
                        .substringBefore(' ')
                require(digest.matches(Regex("[0-9a-f]{64}"))) { "Source SHA-256 unavailable." }
                Part(file.path, file.size, digest, file.modifiedSeconds)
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
        )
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
        progress: (Long) -> Unit,
    ) {
        validate()
        runner
            .execute(
                Command(
                    installation.path,
                    // ADB exec-out escapes arguments after the command on the host.
                    prefix + listOf("exec-out", "cat", path),
                    timeoutMs = timeoutMs,
                    transfer = FileTransfer(file, size, progress),
                )
            )
            .checked()
    }

    private fun checkPackage(id: String) {
        require(id.matches(Regex("[A-Za-z][A-Za-z0-9_.]*")))
    }

    private fun quote(path: String) = "'" + path.replace("'", "'\\''") + "'"
}
