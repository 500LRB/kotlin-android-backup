package local.androidbackup.adb

import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*

data class ToolsProgress(val phase: String, val bytes: Int, val total: Int)

// Stable channel, repository2-3.xml. Update pins only after checking the published archive checksums.
internal data class ToolsArchive(val windows: Boolean, val size: Int, val sha256: String) {
    val url = "https://dl.google.com/android/repository/platform-tools_r37.0.3-${if (windows) "win" else "linux"}.zip"
    val executable = if (windows) "adb.exe" else "adb"
    val files = setOf("NOTICE.txt", "source.properties", executable) +
        if (windows) setOf("AdbWinApi.dll", "AdbWinUsbApi.dll") else setOf("lib64/libc++.so")
}

internal fun toolsArchive(windows: Boolean) = if (windows)
    ToolsArchive(true, 8188601, "89d108360a3bf2924d3bea837239edaccc22fd6ff5befd3787c4348a9fe4f09d")
else ToolsArchive(false, 9571024, "214548146cadb2ca3508143d8a1d4be4c59de5bb837253e3ede89ed74cf450d1")

class ManagedTools(private val destination: Path, private val windows: Boolean, private val discovery: Discovery) {
    suspend fun install(progress: (ToolsProgress) -> Unit): Path = withContext(Dispatchers.IO) {
        val archive = toolsArchive(windows)
        require(System.getProperty("os.arch") in setOf("amd64", "x86_64") &&
            (windows || System.getProperty("os.name") == "Linux")) { "Managed tools require x64 Linux or Windows." }
        require(Files.notExists(destination, NOFOLLOW_LINKS)) { "Managed folder exists. Select its ADB manually." }
        val connection = URI(archive.url).toURL().openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        try {
            require(connection.responseCode == 200) { "Google download failed (HTTP ${connection.responseCode})." }
            connection.inputStream.use { input ->
                installArchive(destination, archive, input, progress) { discovery.find(it.toString()) }
            }
        } finally {
            connection.disconnect()
        }
    }
}

internal suspend fun installArchive(
    destination: Path, archive: ToolsArchive, input: InputStream, progress: (ToolsProgress) -> Unit,
    validate: suspend (Path) -> Unit,
): Path {
    val bytes = ByteArray(archive.size)
    var pos = 0
    while (pos < bytes.size) {
        currentCoroutineContext().ensureActive()
        val count = input.read(bytes, pos, minOf(65536, bytes.size - pos))
        require(count > 0) { "Truncated Platform Tools download." }
        pos += count
        progress(ToolsProgress("Downloading", pos, bytes.size))
    }
    require(input.read() == -1 && MessageDigest.isEqual(
        HexFormat.of().parseHex(archive.sha256), MessageDigest.getInstance("SHA-256").digest(bytes)
    )) { "Platform Tools checksum mismatch." }

    Files.createDirectories(destination.parent)
    val stage = Files.createTempDirectory(destination.parent, ".tools-")
    try {
        // Materialize only fixed runtime paths as regular files, never archive links or permissions.
        val seen = mutableSetOf<String>()
        var expanded = 0
        ZipInputStream(bytes.inputStream()).use { zip ->
            val buffer = ByteArray(65536)
            while (true) {
                val entry = zip.nextEntry ?: break
                require(entry.name.startsWith("platform-tools/") && seen.add(entry.name) && seen.size <= 128)
                val name = entry.name.removePrefix("platform-tools/")
                if (entry.isDirectory && name.isEmpty()) continue
                require(name.split('/').all { it.isNotEmpty() && it != "." && it != ".." && '\\' !in it && ':' !in it })
                val output = if (name in archive.files) {
                    val path = stage.resolve(name)
                    Files.createDirectories(path.parent)
                    Files.newOutputStream(path, CREATE_NEW)
                } else null
                output.use {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = zip.read(buffer)
                        if (count < 0) break
                        expanded += count
                        require(expanded <= 96 * 1024 * 1024) { "Platform Tools expansion limit exceeded." }
                        it?.write(buffer, 0, count)
                    }
                }
                progress(ToolsProgress("Extracting", expanded, 0))
            }
        }
        require(archive.files.all { Files.isRegularFile(stage.resolve(it), NOFOLLOW_LINKS) && Files.size(stage.resolve(it)) > 0 })
        val adb = stage.resolve(archive.executable)
        if (!archive.windows) require(adb.toFile().setExecutable(true, true))
        validate(adb)
        currentCoroutineContext().ensureActive()
        require(Files.notExists(destination, NOFOLLOW_LINKS)) { "Managed folder already exists." }
        Files.move(stage, destination, ATOMIC_MOVE)
        return destination.resolve(archive.executable)
    } finally {
        if (Files.isDirectory(stage, NOFOLLOW_LINKS))
            Files.walk(stage).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}
