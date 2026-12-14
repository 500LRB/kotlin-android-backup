package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import local.androidbackup.backup.*

@Composable
internal fun RecoveryBrowser(listing: RecoveryListing, close: () -> Unit, review: (InterruptedBackup) -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Interrupted backups") },
        text = {
            Column {
                Detail("Journal counts are provisional. Review reads the source again. Only matching plans can reuse rehashed files after confirmation.")
                if (listing.unreadable > 0) Notice("${listing.unreadable} unreadable journals ignored.")
                if (listing.entries.isEmpty()) Detail("No interrupted backups found here.")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(listing.entries) { entry ->
                        Panel {
                            Text("${entry.status} • ${entry.operation}")
                            Detail("${entry.completed} of ${entry.count} payloads at last checkpoint")
                            if (entry.status.startsWith("Published")) {
                                Notice("Check the published snapshot before retrying.")
                            } else {
                                if (!entry.hasSelection) Detail("Reselect the original items first. This journal has no saved selection.")
                                TextButton({ review(entry) }) {
                                    Text(if (entry.hasSelection) "Recheck saved selection" else "Check current selection")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Close") } },
    )
}
