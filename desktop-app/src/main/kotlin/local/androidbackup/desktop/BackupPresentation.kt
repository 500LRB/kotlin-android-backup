package local.androidbackup.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import local.androidbackup.backup.*

internal data class AppBadge(val name: String?, val icon: ImageBitmap?)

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
    val app = item.choice.isApp
    val id = item.choice.id
    Panel {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (app) AppIcon(id, badge)
            Column(Modifier.weight(1f)) {
                val name = if (app) badge?.name ?: id else id.substringAfterLast('/')
                Heading(name)
                if (app && name != id) Detail(id)
                CapabilityBadge(adbCapability(available = true))
                if (app) {
                    Detail(
                        "Version ${item.versionName ?: "unknown"}  •  Code ${item.version ?: "unknown"}"
                    )
                    Detail("APK selected  •  App data unavailable")
                }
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
    WizardSteps(backupSteps, current = 2)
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
                "${formatDuration(status.elapsedSeconds)} elapsed",
                status.speed?.let { "${formatSize(it)}/s" },
                status.itemEtaSeconds?.let { "File ETA ${formatDuration(it)}" },
            )
            .joinToString("  •  ")
    )
    if (diagnostics) Detail("${status.phase}  •  ${status.item}")
}

@Composable
internal fun AppIcon(packageId: String, badge: AppBadge?) {
    if (badge?.icon != null) {
        Image(badge.icon, "${badge.name ?: packageId} app icon", Modifier.size(36.dp))
    } else {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                Text("APK", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

internal fun formatDuration(seconds: Long): String =
    buildList {
            val hours = seconds / 3600
            val minutes = seconds / 60 % 60
            if (hours > 0) add("${hours}h")
            if (minutes > 0) add("${minutes}m")
            add("${seconds % 60}s")
        }
        .joinToString(" ")
