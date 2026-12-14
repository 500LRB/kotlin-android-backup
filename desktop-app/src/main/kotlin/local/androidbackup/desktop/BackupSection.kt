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
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus
import local.androidbackup.core.Inspection

internal fun selectionRoots(items: Collection<Choice>): List<Choice> {
    val roots = items.filter { it.directory }.map { it.id }.toSet()
    return items.filter { item ->
        generateSequence(item.id.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
            .takeWhile(String::isNotEmpty)
            .none { it in roots }
    }
}

internal class BackupWorkflow(
    val source: BackupSource,
    private val info: Inspection,
    private val allowLargeBackups: Boolean = false,
    private val fastBackup: Boolean = false,
    profiles: DeviceProfiles? = null,
) {
    val previews = ApkPreviews(source, profiles, info.profileKey, info.fields["Resource locale"])

    suspend fun review(items: Set<Choice>) =
        withContext(Dispatchers.IO) {
            BackupPlan(
                source.session.serial,
                source.user,
                info.fields,
                selectionRoots(items).sortedBy { it.id }.map { source.inspect(it) },
                allowLargeBackups,
                fastBackup,
            )
        }

    suspend fun execute(
        destination: Path,
        plan: BackupPlan,
        status: (TransferStatus) -> Unit,
        event: (ExecutionEvent) -> Unit,
    ): BackupResult {
        source.validate()
        return DirectoryBackup(previews = previews::fromCapture) { choice -> source.describe(choice).also { source.validate() } }
            .write(destination, plan, source.batchCopier(), source::inspect, status, event)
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
    var recoveries by remember { mutableStateOf<RecoveryListing?>(null) }
    var review by remember { mutableStateOf<BackupPlan?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<BackupResult?>(null) }
    var queue by remember { mutableStateOf<ExecutionQueue?>(null) }
    val reviewBadges = remember { mutableStateMapOf<String, AppBadge>() }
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

    fun startBackup(plan: BackupPlan) {
        val execution =
            ExecutionQueue(
                plan.items.map { item ->
                    QueueItem(
                        item.choice.id,
                        when {
                            item.choice.isApp -> QueueKind.APPLICATION
                            item.choice.directory -> QueueKind.FOLDER
                            else -> QueueKind.FILE
                        },
                        item.parts.sumOf { it.size },
                        item.parts.map { QueueComponent(it.path, it.size) } +
                            item.directories
                                .filterNot { it == item.choice.id }
                                .map { QueueComponent(it, null) },
                    )
                },
                "Backup",
            )
        queue = execution
        result = null
        executing = true
        runTask {
            try {
                val saved =
                    flow.execute(
                        requireNotNull(destination),
                        plan,
                        { events.value = it },
                        execution::accept,
                    )
                result = saved
                execution.finish(
                    ExecutionStatus.VERIFIED,
                    if (saved.warnings.isEmpty()) "Snapshot committed"
                    else "Snapshot committed with warnings",
                )
            } catch (cancelled: CancellationException) {
                execution.finish(
                    ExecutionStatus.CANCELLED,
                    "Backup cancelled • Verified staged files may be reused",
                )
                throw cancelled
            } catch (failure: Exception) {
                execution.finish(
                    ExecutionStatus.FAILED,
                    "Error • ${failure.message ?: "Backup failed"}",
                )
                throw failure
            } finally {
                executing = false
            }
        }
    }
    recoveries?.let { listing ->
        RecoveryBrowser(listing, { recoveries = null }) { entry ->
            recoveries = null
            runTask {
                val dir = requireNotNull(destination)
                val choices = if (entry.hasSelection) recoveryChoices(dir, entry) else selection.selected
                require(choices.isNotEmpty()) { "Select the original items before checking this journal." }
                val plan = flow.review(choices)
                require(withContext(Dispatchers.Default) { entry.matches(plan) }) {
                    "Device, profile, source or selection changed. Review a new backup."
                }
                selection.selected = choices
                reviewBadges.clear()
                review = plan
            }
        }
    }
    layout(
        {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Detail(
                    "Device ${flow.source.session.serial}  •  Android user ${flow.source.user}  •  Standard ADB"
                )
                val execution = queue
                if (execution != null) {
                    val state by execution.state.collectAsState()
                    val saved = result
                    Heading(
                        when {
                            executing -> "Creating directory backup"
                            saved != null && saved.warnings.isEmpty() -> "Completed and verified"
                            saved != null -> "Completed with warnings"
                            state.outcome == ExecutionStatus.CANCELLED -> "Backup cancelled"
                            else -> "Backup failed"
                        }
                    )
                    Detail(saved?.directory?.toString() ?: destination.toString())
                    saved?.durabilityWarning?.let { Notice(it) }
                    saved?.warnings?.firstOrNull { "optional app previews" in it }?.let { Notice(it) }
                    if (state.warningCount > 0)
                        Detail("${state.warningCount} warning(s) in diagnostic log")
                    if (!executing) ReportExport(execution, saved?.warnings?.size ?: state.warningCount, pickDirectory)
                    ExecutionQueueView(execution, Modifier.weight(1f)) { id ->
                        reviewBadges[id]
                            ?: review
                                ?.items
                                ?.firstOrNull { it.choice.id == id }
                                ?.let { selection.badge(it.choice) }
                    }
                } else if (review == null) {
                    selection.Content(flow, busy, Modifier.weight(1f)) { items ->
                        runTask { for (item in items) selection.describe(flow, item) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ pickDirectory()?.let { destination = it } }, enabled = !busy,
                            modifier = Modifier.weight(1f)) {
                            Text(destination?.toString() ?: "Choose destination directory", maxLines = 1)
                        }
                        OutlinedButton({
                            val dir = destination ?: pickDirectory() ?: return@OutlinedButton
                            destination = dir
                            runTask { recoveries = interruptedBackups(dir) }
                        }, enabled = !busy) { Text("Interrupted backups") }
                    }
                } else {
                    val plan = review!!
                    Text("Destination  •  $destination")
                    Detail(
                        "Unencrypted directory • APKs include package-manager splits. Shared folders exclude hidden entries, cache folders and links. Private app data is excluded."
                    )
                    if (flow.source.exclusions.patterns.isNotEmpty())
                        Notice("Excluded names • " + flow.source.exclusions.patterns.joinToString(", "))
                    if (plan.items.any { it.choice.category == REMOVABLE })
                        Notice("Removable files restore into Volume-ID subfolders in the target profile’s public folders.")
                    if (plan.fastBackup)
                        Notice("Fast backup uses size and modification time for the final source recheck of eligible personal files. Transfers still require SHA-256 matching.")
                    val skippedPaths = remember(plan) { plan.items.sumOf { it.skippedUnsafePaths } }
                    if (skippedPaths > 0) Notice("$skippedPaths unsupported path(s) will be skipped.")
                    LazyColumn(Modifier.weight(1f)) {
                        items(plan.items, key = { it.choice }) { item ->
                            var badge by remember(item) { mutableStateOf<AppBadge?>(null) }
                            if (item.choice.isApp)
                                LaunchedEffect(item) {
                                    badge = flow.previews.reviewed(item)
                                    badge?.let { reviewBadges[item.choice.id] = it }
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
                            queue != null -> 4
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
                        } else if (queue != null) {
                            if (result == null)
                                OutlinedButton({
                                    queue = null
                                    review = null
                                    message = ""
                                }) {
                                    Text("Review again")
                                }
                            Button(close) { Text("Finish") }
                        } else {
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
                                Button({ startBackup(requireNotNull(review)) }) {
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
