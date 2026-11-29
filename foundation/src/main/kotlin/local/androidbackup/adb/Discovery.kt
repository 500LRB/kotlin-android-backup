package local.androidbackup.adb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

data class Installation(val path: Path, val version: String, val revision: String?)
data class Locations(
    val windows: Boolean, val home: Path, val managed: Path, val env: Map<String, String>
) {
    fun candidates(custom: String?): List<Path> {
        if (!custom.isNullOrBlank()) return listOf(Path.of(custom).also {
            if (!it.isAbsolute) throw AdbFailure("Enter the full path to the ADB executable.")
        })
        val name = if (windows) "adb.exe" else "adb"
        val separator = if (windows) ';' else ':'
        val path = env["PATH"].orEmpty().split(separator).filter { it.isNotBlank() }.mapNotNull {
            try { Path.of(it).takeIf(Path::isAbsolute)?.resolve(name) } catch (_: InvalidPathException) { null }
        }
        val sdk = buildList {
            addAll(listOfNotNull(env["ANDROID_HOME"], env["ANDROID_SDK_ROOT"]).filter(String::isNotBlank).map(Path::of))
            add(home.resolve("Android/Sdk"))
            env["LOCALAPPDATA"]?.let { add(Path.of(it).resolve("Android/Sdk")) }
        }.filter(Path::isAbsolute).map { it.resolve("platform-tools").resolve(name) }
        return (path + sdk + listOf(managed.resolve(name))).distinct()
    }
}

class Discovery(private val locations: Locations, private val runner: CommandRunner,
                private val executable: (Path) -> Boolean = { Files.isRegularFile(it) && Files.isExecutable(it) }) {
    suspend fun find(custom: String?): Installation = withContext(Dispatchers.IO) {
        val candidates = try { locations.candidates(custom) } catch (_: InvalidPathException) {
            throw AdbFailure("The ADB path is invalid.")
        }
        var lastError: String? = null
        for (path in candidates) {
            if (!executable(path)) continue
            try {
                val output = runner.execute(Command(path, listOf("version"))).checked()
                val version = Regex("""(?m)^Android Debug Bridge version (\d+)\.(\d+)\.(\d+)\s*$""").find(output)
                    ?: throw AdbFailure("The selected executable did not report an ADB version.")
                val (major, minor, patch) = version.destructured
                if (major != "1" || minor != "0" || (patch.toIntOrNull() ?: 0) < 41)
                    throw AdbFailure("ADB 1.0.41 or newer in the 1.0 series is required. Install current Android Platform Tools.")
                val revision = Regex("""(?m)^Version ([\w.\-]+)""").find(output)?.groupValues?.get(1)
                return@withContext Installation(path, "$major.$minor.$patch", revision)
            } catch (error: AdbFailure) { lastError = error.message }
        }
        throw AdbFailure(lastError ?: "ADB executable missing or inaccessible. Install official Android Platform Tools or select its full path.")
    }
}
