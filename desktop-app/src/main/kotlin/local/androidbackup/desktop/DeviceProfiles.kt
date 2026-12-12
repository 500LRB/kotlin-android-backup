package local.androidbackup.desktop

import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.Properties
import local.androidbackup.backup.AppPreview
import local.androidbackup.backup.Choice
import local.androidbackup.core.Inspection

data class SavedDevice(val key: String, val description: String, val seen: Instant)
internal data class CachedPreview(val hash: String, val preview: AppPreview)

internal fun digest(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** One summary and one replaceable record per package. All calls run on IO. */
class DeviceProfiles(private val directory: Path) {
    private val keyPattern = Regex("[0-9a-f]{64}")
    private fun summary(key: String): Path {
        require(keyPattern.matches(key))
        return directory.resolve("$key.device")
    }

    private fun app(key: String, id: String) = directory.resolve("$key-${digest(id.encodeToByteArray())}.app")

    private fun read(path: Path): Properties {
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(32769) }
        require(bytes.size <= 32768)
        return Properties().apply { load(bytes.inputStream()) }
    }

    private fun write(path: Path, values: Properties) {
        Files.createDirectories(directory)
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
        val tmp = Files.createTempFile(directory, ".profile-", ".tmp")
        try {
            Files.newOutputStream(tmp, LinkOption.NOFOLLOW_LINKS).use { values.store(it, null) }
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    @Synchronized
    fun remember(info: Inspection) {
        val key = info.profileKey ?: return
        val fields = info.fields
        val user = fields["Current user"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return
        val description = listOfNotNull(
            fields["Manufacturer"], fields["Model"], fields["Android"]?.let { "Android $it" },
            "User $user", info.packageCount?.let { "$it packages" }
        ).joinToString(" • ")
        write(summary(key), Properties().apply {
            setProperty("description", description)
            setProperty("seen", Instant.now().toString())
        })
    }

    @Synchronized
    fun list(): List<SavedDevice> {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(directory, "*.device").use { paths ->
            paths.mapNotNull { path ->
                val key = path.fileName.toString().removeSuffix(".device")
                try {
                    val values = read(summary(key))
                    val text = values.getProperty("description")
                    require(text.length <= 2048 && text.none(Char::isISOControl))
                    SavedDevice(key, text, Instant.parse(values.getProperty("seen")))
                } catch (_: Exception) {
                    if (keyPattern.matches(key)) SavedDevice(key, "Unreadable profile", Instant.EPOCH) else null
                }
            }.sortedByDescending { it.seen }
        }
    }

    internal fun candidates(key: String, inventory: List<Choice>): List<Choice> {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(summary(key), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val names = Files.newDirectoryStream(directory, "$key-*.app").use { paths -> paths.toSet() }
        return inventory.filter { app(key, it.id) in names }
    }

    @Synchronized
    internal fun lookup(key: String, id: String, source: String): CachedPreview? {
        if (!Files.isRegularFile(summary(key), LinkOption.NOFOLLOW_LINKS)) return null
        val path = app(key, id)
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        val values = read(path)
        if (source != values.getProperty("source")) return null
        val hash = values.getProperty("sha256")
        require(keyPattern.matches(hash))
        val png = values.getProperty("png")?.let { Base64.getDecoder().decode(it) }
        return CachedPreview(hash, AppPreview(values.getProperty("label"), png))
    }

    @Synchronized
    internal fun save(key: String, id: String, source: String, entry: CachedPreview) {
        // Do not resurrect a profile removed while a preview was loading.
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(summary(key), LinkOption.NOFOLLOW_LINKS)) return
        write(app(key, id), Properties().apply {
            setProperty("source", source)
            setProperty("sha256", entry.hash)
            entry.preview.label?.let { setProperty("label", it) }
            entry.preview.png?.let { setProperty("png", Base64.getEncoder().encodeToString(it)) }
        })
    }

    @Synchronized
    fun remove(key: String) {
        val device = summary(key)
        require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
        val pattern = Regex("$key-[0-9a-f]{64}\\.app")
        Files.newDirectoryStream(directory, "$key-*.app").use { paths ->
            for (path in paths) if (pattern.matches(path.fileName.toString())) Files.delete(path)
        }
        Files.deleteIfExists(device)
    }
}
