package local.androidbackup.desktop

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import java.nio.file.Path
import kotlinx.coroutines.*
import local.androidbackup.core.ReportFormat

@Composable
internal fun ReportExport(queue: ExecutionQueue, warnings: Int, pick: () -> Path?) {
    val scope = rememberCoroutineScope()
    var message by remember(queue) { mutableStateOf("") }
    var saving by remember(queue) { mutableStateOf(false) }
    Row {
        for (format in ReportFormat.entries) {
            TextButton({
                val directory = pick() ?: return@TextButton
                saving = true
                scope.launch {
                    try {
                        val file = withContext(Dispatchers.IO) { queue.report(warnings).export(directory, format) }
                        message = "Saved ${file.fileName}"
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        message = "Report export failed. Check folder permissions and free space."
                    } finally {
                        saving = false
                    }
                }
            }, enabled = !saving) { Text("Export sanitized ${format.name}") }
        }
    }
    if (message.isNotBlank()) Detail(message)
}
