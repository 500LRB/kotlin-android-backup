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

/** One summary and one shared record per package and resource context. All calls run on IO. */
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

    private val sharedName = Regex("[0-9a-f]{64}-[0-9a-f]{64}[.]preview")
    private val legacyName = Regex("[0-9a-f]{64}-[0-9a-f]{64}[.]app")
    private fun shared(id: String, context: String): Path {
        require(keyPattern.matches(context))
        return directory.resolve("${digest(id.encodeToByteArray())}-$context.preview")
    }

    private fun active(key: String) = Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) &&
        Files.isRegularFile(summary(key), LinkOption.NOFOLLOW_LINKS)

    @Synchronized
    internal fun candidates(key: String, inventory: List<Choice>): List<Choice> {
        if (!active(key)) return emptyList()
        val ids = Files.newDirectoryStream(directory).use { paths ->
            paths.mapNotNull {
                val name = it.fileName.toString()
                when {
                    sharedName.matches(name) -> name.take(64)
                    legacyName.matches(name) && name.startsWith("$key-") -> name.substring(65, 129)
                    else -> null
                }
            }.toSet()
        }
        return inventory.filter { digest(it.id.encodeToByteArray()) in ids }
    }

    @Synchronized
    internal fun lookup(key: String, id: String, source: String, context: String): CachedPreview? {
        if (!active(key)) return null
        val shared = shared(id, context)
        val legacy = app(key, id)
        val migrate = !Files.exists(shared, LinkOption.NOFOLLOW_LINKS)
        val path = if (migrate) legacy else shared
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        val values = read(path)
        if (migrate && source != values.getProperty("source")) return null
        val hash = values.getProperty("sha256")
        require(keyPattern.matches(hash))
        val png = values.getProperty("png")?.let { Base64.getDecoder().decode(it) }
        val cached = CachedPreview(hash, AppPreview(values.getProperty("label"), png))
        if (migrate) save(key, id, context, cached)
        return cached
    }

    @Synchronized
    internal fun save(key: String, id: String, context: String, entry: CachedPreview) {
        if (!active(key)) return
        val path = shared(id, context)
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            val records = Files.newDirectoryStream(directory, "*.preview").use { paths ->
                paths.filter { sharedName.matches(it.fileName.toString()) }
            }
            if (records.size >= 512) records.sortedBy { Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS) }
                .take(records.size - 511).forEach { Files.deleteIfExists(it) }
        }
        write(path, Properties().apply {
            setProperty("sha256", entry.hash)
            entry.preview.label?.let { setProperty("label", it) }
            entry.preview.png?.let { setProperty("png", Base64.getEncoder().encodeToString(it)) }
        })
        Files.deleteIfExists(app(key, id))
    }

    @Synchronized
    fun clearPreviews() {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory).use { paths ->
            for (path in paths) {
                val name = path.fileName.toString()
                if (sharedName.matches(name) || legacyName.matches(name)) Files.deleteIfExists(path)
            }
        }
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
