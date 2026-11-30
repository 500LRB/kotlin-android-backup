package local.androidbackup.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import java.nio.file.Files
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlinx.coroutines.*
import local.androidbackup.backup.*
import net.dongliu.apk.parser.ApkFile

internal data class AppBadge(val name: String?, val icon: ImageBitmap?)

internal suspend fun BackupWorkflow.badges(plan: BackupPlan): Map<String, AppBadge> =
    withContext(Dispatchers.IO) {
        buildMap {
            for (item in plan.items.filter { it.choice.category.endsWith("apps") }) {
                val base =
                    item.parts.firstOrNull { it.path.endsWith("/base.apk") }
                        ?: item.parts.singleOrNull()
                        ?: continue
                if (base.size > 128L * 1024 * 1024) continue
                val temp = Files.createTempFile("app-review-", ".apk")
                try {
                    source.copy(base, temp) {}
                    ZipFile(temp.toFile()).use { zip ->
                        if (
                            listOf("AndroidManifest.xml", "resources.arsc").any {
                                val entry = zip.getEntry(it)
                                entry != null && entry.size !in 0..16_777_216
                            }
                        )
                            return@use
                        ApkFile(temp.toFile()).use { apk ->
                            val meta = apk.apkMeta
                            val name = meta.label?.takeIf { it.isNotBlank() && !it.startsWith("@") }
                            val entry =
                                apk.iconPaths
                                    .asSequence()
                                    .map { it.path }
                                    .filter {
                                        it.endsWith(".png", true) || it.endsWith(".jpg", true)
                                    }
                                    .mapNotNull(zip::getEntry)
                                    .firstOrNull { it.size in 1..2_097_152 }
                            val icon =
                                if (entry != null && entry.size in 1..2_097_152)
                                    zip.getInputStream(entry).use { stream ->
                                        ImageIO.createImageInputStream(stream).use image@{ input ->
                                            val reader =
                                                ImageIO.getImageReaders(input)
                                                    .asSequence()
                                                    .firstOrNull() ?: return@image null
                                            try {
                                                reader.input = input
                                                if (
                                                    reader.getWidth(0) in 1..1024 &&
                                                        reader.getHeight(0) in 1..1024
                                                )
                                                    reader.read(0).toComposeImageBitmap()
                                                else null
                                            } finally {
                                                reader.dispose()
                                            }
                                        }
                                    }
                                else null
                            put(item.choice.id, AppBadge(name, icon))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    /* Optional artwork and labels have UI fallbacks. */
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
        }
    }

internal fun formatSize(bytes: Long): String {
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.lastIndex) {
        value /= 1024
        i++
    }
    return if (i == 0) "$bytes B" else "%.1f %s".format(value, units[i])
}

@Composable
internal fun ReviewItem(item: Capture, badge: AppBadge?) {
    var expanded by remember(item) { mutableStateOf(false) }
    val app = item.choice.category.endsWith("apps")
    val id = item.choice.id
    Panel {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (app) {
                if (badge?.icon != null)
                    Image(badge.icon, "${badge.name ?: id} app icon", Modifier.size(40.dp))
                else
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                            Text("APK", style = MaterialTheme.typography.labelMedium)
                        }
                    }
            }
            Column(Modifier.weight(1f)) {
                Heading(
                    badge?.name
                        ?: (if (app) id.substringAfterLast('.') else id.substringAfterLast('/'))
                            .replace('_', ' ')
                            .replaceFirstChar(Char::uppercase)
                )
                Detail(id)
                if (app)
                    Detail(
                        "Version ${item.versionName ?: "unknown"}  •  Code ${item.version ?: "unknown"}"
                    )
            }
            Text(formatSize(item.parts.sumOf { it.size }))
        }
        TextButton({ expanded = !expanded }) {
            Text(
                (if (expanded) "Hide" else "Show") +
                    " ${item.parts.size} " +
                    if (app) "APK components" else "files"
            )
        }
        if (expanded)
            item.parts.forEach {
                Detail("${it.path.substringAfterLast('/')}  •  ${formatSize(it.size)}")
            }
        if (item.directories.isNotEmpty())
            Detail("${item.directories.size} directories, including empty folders")
    }
}

@Composable
internal fun OperationBar(status: TransferStatus?, cancel: () -> Unit) {
    var diagnostics by remember { mutableStateOf(false) }
    val verifying =
        status?.phase?.let { it.startsWith("Verifying") || it.startsWith("Rechecking") } == true
    Row(verticalAlignment = Alignment.CenterVertically) {
        Heading("Step 3 of 4  •  " + if (verifying) "Verification" else "Backup in progress")
        Spacer(Modifier.weight(1f))
        TextButton({ diagnostics = !diagnostics }) { Text("Diagnostics") }
        TextButton(cancel) { Text("Cancel operation") }
    }
    if (status == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f)) {
            Detail("Overall  •  ${formatSize(status.bytes)} / ${formatSize(status.total)}")
            if (status.total > 0)
                LinearProgressIndicator(
                    progress = { status.bytes.toFloat() / status.total },
                    modifier = Modifier.fillMaxWidth(),
                )
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Column(Modifier.weight(1f)) {
            val total = status.itemSize
            val bytes = status.itemBytes
            val amount =
                if (bytes != null && total != null)
                    "  •  ${formatSize(bytes)} / ${formatSize(total)}"
                else ""
            Detail("${status.phase}  •  ${status.item.substringAfterLast('/')}$amount")
            if (total != null && total > 0 && bytes != null)
                LinearProgressIndicator(
                    progress = { bytes.toFloat() / total },
                    modifier = Modifier.fillMaxWidth(),
                )
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    Detail(
        listOfNotNull(
                "${status.completed} completed • ${status.count-status.completed} remaining",
                "${status.elapsedSeconds}s elapsed",
                status.speed?.let { "${formatSize(it)}/s" },
                status.itemEtaSeconds?.let { "File ETA ${it}s" },
            )
            .joinToString("  •  ")
    )
    if (diagnostics) Detail("${status.phase}  •  ${status.item}")
}
