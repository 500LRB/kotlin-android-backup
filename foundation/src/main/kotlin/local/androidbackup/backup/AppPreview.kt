package local.androidbackup.backup

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

private const val MAX_PNG = 16 * 1024
internal const val MAX_THUMBNAILS = 16 * 1024 * 1024
internal fun thumbnailName(index: Int) = "icon-$index.png"

/** Presentation only. Neither field is a package identifier or a signer assertion. */
class AppPreview(val label: String?, val png: ByteArray?) {
    init {
        require(label != null || png != null)
        if (label != null) require(label.isNotBlank() && label.length <= 160 &&
            label.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
        if (png != null) validateThumbnail(png)
    }
}

// Accept only the small, non-interlaced RGBA images produced by the thumbnail writer.
// Check dimensions and exclude ancillary chunks (including compressed metadata) before decoding.
private fun validateThumbnail(bytes: ByteArray) {
    require(bytes.size in 45..MAX_PNG)
    val input = ByteBuffer.wrap(bytes)
    require(input.long == 0x89504e470d0a1a0aUL.toLong())
    var data = false
    while (true) {
        val length = input.int
        val offset = input.position()
        require(length in 0..input.remaining() - 8)
        val type = input.int
        if (offset == 12) {
            require(type == 0x49484452 && length == 13) // IHDR
            require(input.int in 1..48 && input.int in 1..48)
            require(input.int == 0x08060000 && input.get().toInt() == 0)
        } else when (type) {
            0x49444154 -> data = true // IDAT
            0x49454e44 -> require(data && length == 0 && input.remaining() == 4) // IEND
            else -> error("Unsupported thumbnail chunk.")
        }
        input.position(offset + 4 + length)
        require(input.int == CRC32().apply { update(bytes, offset, length + 4) }.value.toInt())
        if (type == 0x49454e44) break
    }
    requireNotNull(ImageIO.read(MemoryCacheImageInputStream(ByteArrayInputStream(bytes))))
}

internal fun readPreview(root: Path, index: Int, json: JsonObject, reserve: (Int) -> Unit = {}): AppPreview {
    val label = json["label"]?.jsonPrimitive?.also { require(it.isString) }?.content
    val png = json["thumbnail"]?.jsonObject?.let { thumbnail ->
        val name = thumbnailName(index)
        require(thumbnail["file"] == JsonPrimitive(name))
        val size = thumbnail.getValue("size").jsonPrimitive.int
        require(size in 1..MAX_PNG && thumbnail["size"] == JsonPrimitive(size))
        reserve(size) // Charge malformed images too, before any I/O or decoding.
        val path = root.resolve(name)
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == size.toLong())
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(size + 1) }
        require(bytes.size == size)
        bytes
    }
    return AppPreview(label, png)
}

internal suspend fun addPreviews(
    manifest: JsonObject,
    remainingBytes: Int,
    previews: Map<Int, AppPreview>,
    output: Path,
    created: MutableList<Path>,
    sync: StorageSync,
    omitted: () -> Unit,
): JsonObject {
    var budget = remainingBytes
    val entries = manifest.getValue("items").jsonArray.mapIndexed { index, entry ->
        val preview = previews[index] ?: return@mapIndexed entry
        currentCoroutineContext().ensureActive()
        val png = preview.png
        val name = thumbnailName(index)
        val metadata = buildJsonObject {
            preview.label?.let { put("label", it) }
            if (png != null) putJsonObject("thumbnail") {
                put("file", name)
                put("size", png.size)
            }
        }
        // The optional field must never push an otherwise valid manifest over the size limit.
        val cost = ",\"preview\":".length + metadata.toString().encodeToByteArray().size
        if (cost > budget) {
            omitted()
            return@mapIndexed entry
        }
        if (png != null) {
            val path = output.resolve(name)
            try {
                Files.newOutputStream(path, CREATE_NEW).use {
                    created.add(path)
                    it.write(png)
                }
                sync.file(path)
                readPreview(output, index, metadata)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never remove an existing file if CREATE_NEW failed.
                if (created.lastOrNull() == path) Files.deleteIfExists(path)
                omitted()
                return@mapIndexed entry
            }
        }
        budget -= cost
        JsonObject(entry.jsonObject + ("preview" to metadata))
    }
    return JsonObject(manifest + ("items" to JsonArray(entries)))
}
