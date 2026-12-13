package local.androidbackup.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.androidbackup.backup.AppPreview
import local.androidbackup.backup.BackupSource
import local.androidbackup.backup.Capture
import local.androidbackup.backup.Choice
import local.androidbackup.backup.FileInfo
import net.dongliu.apk.parser.ApkFile

private const val TRANSFER_LIMIT = 16L * 1024 * 1024
private const val LOCAL_APK_LIMIT = 128L * 1024 * 1024

internal fun AppPreview.badge() = AppBadge(label, png?.let {
    ImageIO.read(MemoryCacheImageInputStream(it.inputStream())).toComposeImageBitmap()
})

/** Inventory can read matching cached artwork. Only explicit selection can fetch an APK. */
internal class ApkPreviews(
    private val source: BackupSource,
    private val profiles: DeviceProfiles? = null,
    private val profileKey: String? = null,
    private val locale: String? = null,
) {
    private val lock = Mutex()
    private val cache = LinkedHashMap<String, CachedPreview>(16, 0.75f, true)

    suspend fun candidates(inventory: List<Choice>): List<Choice> = withContext(Dispatchers.IO) {
        if (profileKey == null || profiles == null) emptyList()
        else runCatching { profiles.candidates(profileKey, inventory) }.getOrDefault(emptyList())
    }

    suspend fun load(item: Choice, version: String?, files: List<FileInfo>, selected: Boolean): AppBadge? =
        withContext(Dispatchers.IO) { resolve(item, version, files, selected)?.badge()?.copy(provisional = !selected) }

    suspend fun reviewed(item: Capture): AppBadge? =
        withContext(Dispatchers.IO) { fromCapture(item, null)?.badge() }

    suspend fun fromCapture(item: Capture, verifiedBase: Path?): AppPreview? {
        val base = item.parts.firstOrNull { it.path.endsWith("/base.apk") }
            ?: item.parts.singleOrNull() ?: return null
        return resolve(item.choice, item.version, item.parts.map { FileInfo(it.path, it.size, it.modifiedSeconds) },
            selected = false, expectedHash = base.hash, local = verifiedBase)
    }

    private suspend fun resolve(
        item: Choice, version: String?, files: List<FileInfo>, selected: Boolean,
        expectedHash: String? = null, local: Path? = null,
    ): AppPreview? = lock.withLock {
        val base = files.firstOrNull { it.path.endsWith("/base.apk") } ?: files.singleOrNull()
            ?: return@withLock null
        val profile = profileKey
        val device = profile?.takeIf { version != null && files.all { it.modifiedSeconds != null } }
        val key = digest(buildString {
            appendLine(device)
            appendLine(item.id)
            appendLine(item.category)
            appendLine(version)
            for (file in files) {
                appendLine(file.path)
                appendLine(file.size)
                appendLine(file.modifiedSeconds)
            }
        }.encodeToByteArray())
        // Installation directories and mtimes differ across devices. Even identical
        // resource context only yields a hint until we check the base APK digest.
        val context = digest(buildString {
            appendLine(item.id)
            appendLine(version)
            appendLine(java.util.Locale.getDefault().toLanguageTag())
            appendLine(locale)
            files.sortedBy { it.path.substringAfterLast('/') }.forEach {
                appendLine(it.path.substringAfterLast('/'))
                appendLine(it.size)
            }
        }.encodeToByteArray())
        val memory = cache[key]
        val shared = if (memory == null && version != null && profile != null)
            runCatching { profiles?.lookup(profile, item.id, key, context) }.getOrNull() else null
        if (!selected && expectedHash == null) return@withLock (memory ?: shared)?.preview
        val cached = memory ?: shared?.takeIf {
            if (expectedHash != null) it.hash == expectedHash
            else try {
                source.previewDigest(base) == it.hash
            } catch (_: local.androidbackup.adb.AdbFailure) {
                false
            }
        }
        val entry = if (cached != null && (expectedHash == null || cached.hash == expectedHash)) cached
        else {
            val fresh = try {
                when {
                    local != null -> readApkPreview(local, LOCAL_APK_LIMIT)?.let {
                        CachedPreview(requireNotNull(expectedHash), it)
                    }
                    selected && base.size in 1..TRANSFER_LIMIT -> download(base)
                    else -> null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // Unreadable APKs and unsupported resources are optional.
            } ?: return@withLock null
            if (profile != null && version != null) runCatching { profiles?.save(profile, item.id, context, fresh) }
            fresh
        }
        cache[key] = entry
        if (cache.size > 256) cache.remove(cache.keys.first())
        entry.preview
    }

    private suspend fun download(base: FileInfo): CachedPreview? {
        val temp = Files.createTempFile("app-preview-", ".apk")
        return try {
            source.copyPreview(base, temp)
            if (Files.size(temp) != base.size) return null
            val preview = readApkPreview(temp) ?: return null
            CachedPreview(digest(Files.readAllBytes(temp)), preview)
        } finally {
            try {
                Files.deleteIfExists(temp)
            } catch (_: IOException) {
                temp.toFile().deleteOnExit()
            }
        }
    }
}

internal fun readApkBadge(file: Path) = readApkPreview(file)?.badge()

private fun readApkPreview(file: Path, limit: Long = TRANSFER_LIMIT): AppPreview? {
    if (
        !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(file) !in 1..limit
    )
        return null
    return ZipFile(file.toFile()).use { zip ->
        for (name in listOf("AndroidManifest.xml", "resources.arsc")) {
            val entry = zip.getEntry(name) ?: continue
            if (entry.size !in 0..16_777_216) return null
        }
        ApkFile(file.toFile()).use { apk ->
            val name =
                apk.apkMeta.label
                    ?.takeIf { it.isNotBlank() && !it.startsWith("@") }
                    ?.filterNot(Char::isISOControl)
                    ?.take(160)
                    ?.takeIf(String::isNotBlank)
            val icon =
                try {
                    readIcon(apk, zip)
                } catch (_: Exception) {
                    null
                }
            if (name == null && icon == null) null else AppPreview(name, icon)
        }
    }
}

@Suppress("DEPRECATION")
private fun readIcon(apk: ApkFile, zip: ZipFile) =
    apk.iconPaths
        .asSequence()
        .map { it.path }
        .filter { it.endsWith(".png", true) || it.endsWith(".jpg", true) }
        .mapNotNull(zip::getEntry)
        .firstOrNull { it.size in 1..2_097_152 }
        ?.let { entry ->
            zip.getInputStream(entry).use { stream ->
                ImageIO.createImageInputStream(stream)?.use image@{ input ->
                    val reader =
                        ImageIO.getImageReaders(input).asSequence().firstOrNull()
                            ?: return@image null
                    try {
                        reader.input = input
                        val width = reader.getWidth(0)
                        val height = reader.getHeight(0)
                        if (width !in 1..1024 || height !in 1..1024) return@image null
                        val image = reader.read(0)
                        val scale = minOf(1.0, 48.0 / maxOf(width, height))
                        val thumbnail =
                            BufferedImage(
                                (width * scale).toInt().coerceAtLeast(1),
                                (height * scale).toInt().coerceAtLeast(1),
                                BufferedImage.TYPE_INT_ARGB,
                            )
                        val graphics = thumbnail.createGraphics()
                        try {
                            graphics.drawImage(image, 0, 0, thumbnail.width, thumbnail.height, null)
                        } finally {
                            graphics.dispose()
                        }
                        ByteArrayOutputStream().use { bytes ->
                            if (ImageIO.write(thumbnail, "png", bytes)) bytes.toByteArray() else null
                        }
                    } finally {
                        reader.dispose()
                    }
                }
            }
        }
