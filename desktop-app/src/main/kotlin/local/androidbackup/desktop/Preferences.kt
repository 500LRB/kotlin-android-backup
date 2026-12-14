package local.androidbackup.desktop

import java.nio.file.*
import java.util.Properties

object Product {
    const val name = "Android Backup"
    const val id = "android-backup"
    const val toolsPage = "https://developer.android.com/tools/releases/platform-tools"
}

enum class Theme { System, Light, Dark }
data class Preferences(
    val theme: Theme = Theme.System,
    val adbPath: String = "",
    val attemptWithoutRoot: Boolean = true,
    val experimentalLegacy: Boolean = false,
    val allowLargeBackups: Boolean = false,
    val fastBackup: Boolean = false,
    val endpoints: List<String> = emptyList(),
    val exclusions: List<String> = emptyList(),
)

class PreferenceFile(private val file: Path) {
    fun load(): Preferences {
        if (Files.notExists(file)) return Preferences()
        val data = Properties()
        Files.newInputStream(file).use(data::load)
        return Preferences(Theme.entries.find { it.name == data.getProperty("theme") } ?: Theme.System,
            data.getProperty("adbPath", ""), data.getProperty("attemptWithoutRoot")?.toBooleanStrictOrNull() ?: true,
            data.getProperty("experimentalLegacy")?.toBooleanStrictOrNull() ?: false,
            data.getProperty("allowLargeBackups")?.toBooleanStrictOrNull() ?: false,
            data.getProperty("fastBackup")?.toBooleanStrictOrNull() ?: false,
            data.getProperty("endpoints", "").split(',').mapNotNull {
                runCatching { local.androidbackup.adb.validateEndpoint(it) }.getOrNull()
            }.distinct().take(16),
            local.androidbackup.backup.Exclusions(data.getProperty("exclusions", "").lines().filter(String::isNotBlank)).patterns)
    }

    fun save(prefs: Preferences) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, ".preferences-", ".tmp")
        try {
            val data = Properties().apply {
                setProperty("theme", prefs.theme.name)
                setProperty("adbPath", prefs.adbPath)
                setProperty("attemptWithoutRoot", prefs.attemptWithoutRoot.toString())
                setProperty("experimentalLegacy", prefs.experimentalLegacy.toString())
                setProperty("allowLargeBackups", prefs.allowLargeBackups.toString())
                setProperty("exclusions", prefs.exclusions.joinToString("\n"))
                setProperty("endpoints", prefs.endpoints.take(16).joinToString(",") { local.androidbackup.adb.validateEndpoint(it) })
                setProperty("fastBackup", prefs.fastBackup.toString())
            }
            Files.newOutputStream(tmp).use { data.store(it, null) }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { Files.deleteIfExists(tmp) }
    }
}
