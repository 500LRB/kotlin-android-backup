package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import local.androidbackup.backup.*
import local.androidbackup.core.Inspection

internal fun selectionRoots(items: Collection<Choice>): List<Choice> {
    val roots = items.filter { it.directory }.map { it.id }.toSet()
    return items.filter { item ->
        generateSequence(item.id.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
            .takeWhile(String::isNotEmpty)
            .none { it in roots }
    }
}

internal class BackupWorkflow(val source: BackupSource, private val info: Inspection) {
    val previews = ApkPreviews(source)

    suspend fun review(items: Set<Choice>) =
        withContext(Dispatchers.IO) {
            BackupPlan(
                source.session.serial,
                source.user,
                info.fields,
                selectionRoots(items).sortedBy { it.id }.map { source.inspect(it) },
            )
        }

    suspend fun execute(
        destination: Path,
        plan: BackupPlan,
        status: (TransferStatus) -> Unit,
    ): BackupResult {
        source.validate()
        return DirectoryBackup().write(destination, plan, source::copy, source::inspect, status)
    }
}

@Composable
internal fun BackupContent(
    flow: BackupWorkflow,
    close: () -> Unit,
    layout: @Composable (@Composable () -> Unit, @Composable () -> Unit, Boolean, Boolean) -> Unit,
    pickDirectory: () -> Path?,
) {
    val scope = rememberCoroutineScope()
    val selection = remember(flow) { BackupSelection() }
    var destination by remember { mutableStateOf<Path?>(null) }
    var review by remember { mutableStateOf<BackupPlan?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<BackupResult?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val events = remember { MutableStateFlow<TransferStatus?>(null) }
    val progress by events.collectAsState()
    fun runTask(block: suspend () -> Unit) {
        busy = true
        message = ""
        events.value = null
        job =
            scope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    message = "Cancelled. Verified staged files can be reused."
                    throw cancelled
                } catch (e: Exception) {
                    message = e.message ?: "Backup operation failed."
                } finally {
                    busy = false
                    events.value = null
                }
            }
    }
    var executing by remember { mutableStateOf(false) }
    layout(
        {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Detail(
                    "Device ${flow.source.session.serial}  •  Android user ${flow.source.user}  •  Standard ADB"
                )
                if (executing) {
                    Heading("Creating directory backup")
                    Detail(destination.toString())
                } else if (result != null) {
                    Heading(
                        if (result!!.warnings.isEmpty()) "Completed and verified"
                        else "Completed with warnings"
                    )
                    Text(result!!.directory.toString())
                    result!!.warnings.take(5).forEach { Detail(it) }
                } else if (review == null) {
                    selection.Content(flow, busy, Modifier.weight(1f)) { items ->
                        runTask { for (item in items) selection.describe(flow, item) }
                    }
                    OutlinedButton({ pickDirectory()?.let { destination = it } }, enabled = !busy) {
                        Text(destination?.toString() ?: "Choose destination directory")
                    }
                } else {
                    val plan = review!!
                    Text("Destination  •  $destination")
                    Detail(
                        "Unencrypted directory • APKs include package-manager splits. Shared folders exclude hidden entries, cache folders and links. Private app data is excluded."
                    )
                    LazyColumn(Modifier.weight(1f)) {
                        items(plan.items, key = { it.choice }) { item ->
                            var badge by remember(item) { mutableStateOf<AppBadge?>(null) }
                            if (item.choice.isApp)
                                LaunchedEffect(item) {
                                    badge =
                                        flow.previews.load(
                                            item.choice,
                                            item.version,
                                            item.parts.map {
                                                FileInfo(it.path, it.size, it.modifiedSeconds)
                                            },
                                        )
                                }
                            ReviewItem(item, badge)
                        }
                    }
                }
                if (message.isNotBlank()) Notice(message)
            }
        },
        {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
                if (executing) {
                    OperationBar(progress) { job?.cancel() }
                } else {
                    val step =
                        when {
                            result != null -> 4
                            review != null -> 2
                            else -> 1
                        }
                    val completed = if (result != null) 4 else step - 1
                    WizardSteps(backupSteps, current = step - 1, finished = result != null)
                    Text(
                        "Step $step of 4  •  " +
                            when (step) {
                                1 -> "Select items and destination"
                                2 -> "Review backup"
                                else -> "Results"
                            }
                    )
                    Row(
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Detail("$completed completed  •  ${4-completed} remaining")
                        }
                        if (busy) {
                            Detail("Reading device…")
                            TextButton({ job?.cancel() }) { Text("Cancel operation") }
                        } else if (result != null) Button(close) { Text("Finish") }
                        else {
                            TextButton(close) { Text("Cancel") }
                            OutlinedButton({ review = null }, enabled = review != null) {
                                Text("Back")
                            }
                            if (review == null) {
                                Button(
                                    { runTask { review = flow.review(selection.selected) } },
                                    enabled =
                                        !busy &&
                                            selection.selected.isNotEmpty() &&
                                            destination != null,
                                ) {
                                    Text("Review ${selection.selected.size} selected items")
                                }
                            } else
                                Button({
                                    val plan = review!!
                                    executing = true
                                    runTask {
                                        try {
                                            result =
                                                flow.execute(destination!!, plan) {
                                                    events.value = it
                                                }
                                        } finally {
                                            executing = false
                                        }
                                    }
                                }) {
                                    Text("Confirm and back up")
                                }
                        }
                    }
                }
            }
        },
        executing,
        busy,
    )
}
