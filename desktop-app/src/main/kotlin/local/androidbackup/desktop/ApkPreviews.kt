package local.androidbackup.desktop

import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.androidbackup.backup.BackupSource
import local.androidbackup.backup.Choice
import local.androidbackup.backup.FileInfo
import net.dongliu.apk.parser.ApkFile

/** Session-only presentation cache. Backup planning and verification always read the source. */
internal class ApkPreviews(private val source: BackupSource) {
    private data class Key(val item: Choice, val version: String?, val base: FileInfo)

    private val lock = Mutex()
    private val cache = LinkedHashMap<Key, AppBadge?>(16, 0.75f, true)

    suspend fun load(item: Choice, version: String?, files: List<FileInfo>): AppBadge? {
        val base = files.firstOrNull { it.path.endsWith("/base.apk") } ?: files.singleOrNull()
        if (base == null || base.size !in 1..16L * 1024 * 1024) return null
        val key = Key(item, version, base)
        return lock.withLock {
            if (cache.containsKey(key)) return@withLock cache[key]
            val badge =
                try {
                    withContext(Dispatchers.IO) { read(base) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withLock null // A transient read failure can be retried.
                }
            cache[key] = badge
            if (cache.size > 256) cache.remove(cache.keys.first())
            badge
        }
    }

    private suspend fun read(base: FileInfo): AppBadge? {
        val temp = Files.createTempFile("app-preview-", ".apk")
        return try {
            source.copyPreview(base, temp)
            if (Files.size(temp) != base.size) return null
            ZipFile(temp.toFile()).use { zip ->
                for (name in listOf("AndroidManifest.xml", "resources.arsc")) {
                    val entry = zip.getEntry(name) ?: continue
                    if (entry.size !in 0..16_777_216) return null
                }
                ApkFile(temp.toFile()).use { apk ->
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
                    AppBadge(name, icon)
                }
            }
        } finally {
            try {
                Files.deleteIfExists(temp)
            } catch (_: IOException) {
                temp.toFile().deleteOnExit()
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
                                graphics.drawImage(
                                    image,
                                    0,
                                    0,
                                    thumbnail.width,
                                    thumbnail.height,
                                    null,
                                )
                            } finally {
                                graphics.dispose()
                            }
                            thumbnail.toComposeImageBitmap()
                        } finally {
                            reader.dispose()
                        }
                    }
                }
            }
}
