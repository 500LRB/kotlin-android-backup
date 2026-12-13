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
import local.androidbackup.core.ExecutionStatus
import local.androidbackup.restore.*

internal class RestoreWizard {
    private var snapshot by mutableStateOf<Snapshot?>(null)
    private val selection = RestoreSelection()
    private var assessments by mutableStateOf<Map<String, Assessment>>(emptyMap())
    private var review by mutableStateOf<List<Assessment>?>(null)
    private val choices = mutableStateMapOf<String, Decision>()
    private var stagingDirectory by mutableStateOf<Path?>(null)
    private val progress = MutableStateFlow<RestoreProgress?>(null)
    private var queue by mutableStateOf<ExecutionQueue?>(null)
    private var job by mutableStateOf<Job?>(null)
    val busy
        get() = job != null

    private var message by mutableStateOf("")
    private val finished
        get() = queue != null

    private var startedAt by mutableLongStateOf(0L)
    private val steps = listOf("Backup", "Select items", "Review", "Restore", "Results")

    private fun run(scope: CoroutineScope, action: suspend () -> Unit) {
        if (busy) return
        message = ""
        startedAt = System.nanoTime()
        job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    action()
                } catch (cancel: CancellationException) {
                    message = "Cancelled. Review the target again before retrying."
                    queue?.finish(ExecutionStatus.CANCELLED, "Restore cancelled")
                    throw cancel
                } catch (failure: Exception) {
                    message = failure.message ?: "Restore operation failed."
                    queue?.finish(ExecutionStatus.FAILED, "Error • $message")
                } finally {
                    if (finished && message.isNotBlank()) {
                        progress.value?.let { last ->
                            message = "${last.phase}  •  ${last.item}  •  $message"
                        }
                    }
                    progress.value = null
                    job = null
                }
            }
        job?.start()
    }

    @Composable
    fun Body(engine: RestoreEngine, scope: CoroutineScope, pick: () -> Path?, enabled: Boolean) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Detail("Target  •  ${engine.inspection.target.serial}  •  Android user ${engine.user}")
            if (!enabled) {
                Notice("Finish the active backup first.")
                return@Column
            }
            val source = snapshot
            if (source != null && source.discardedPreviews > 0)
                Notice("Ignored ${source.discardedPreviews} missing or invalid app preview(s).")
            val plan = review
            if (message.isNotBlank()) Notice(message)
            val execution = queue
            if (execution != null) {
                val state by execution.state.collectAsState()
                val verified = state.verifiedCount
                val skipped = state.skippedCount
                Heading(
                    when {
                        busy -> "Restoring selected items"
                        state.outcome == ExecutionStatus.VERIFIED && skipped > 0 -> "Partially completed"
                        state.outcome == ExecutionStatus.VERIFIED && (state.warningCount > 0 || (source?.discardedPreviews ?: 0) > 0) -> "Completed with warnings"
                        state.outcome == ExecutionStatus.VERIFIED -> "Restore complete"
                        verified > 0 -> "Partially completed"
                        state.outcome == ExecutionStatus.CANCELLED -> "Restore cancelled"
                        else -> "Restore stopped"
                    }
                )
                Detail("$verified verified  •  $skipped skipped")
                if (state.warningCount > 0) Detail("${state.warningCount} warning(s) in diagnostic log")
                if (!busy) ReportExport(execution, state.warningCount + (source?.discardedPreviews ?: 0), pick)
                ExecutionQueueView(execution, Modifier.weight(1f), selection::badge)
            } else if (source == null) {
                Heading("Choose a directory backup")
                Detail(
                    "Select the snapshot folder containing manifest.json. Its payloads will be checked before review."
                )
                Button(
                    {
                        pick()?.let { directory ->
                            run(scope) {
                                snapshot =
                                    importDirectory(directory) { phase ->
                                        progress.value = RestoreProgress(phase, "", 0, 0)
                                    }
                            }
                        }
                    },
                    enabled = !busy,
                ) {
                    Text("Open backup directory")
                }
            } else if (plan == null) {
                Detail("Snapshot ${source.id}  •  Source user ${source.sourceUser}")
                selection.Content(source, assessments, !busy, Modifier.weight(1f))
                StagingLocation(pick)
            } else {
                Heading("Review target changes")
                Detail(
                    "Files use the target profile’s public storage. Android installs each selected app with its complete APK set."
                )
                val required = restoreStagingBytes(plan, choices)
                Detail("Local staging requires ${formatSize(required)} for selected payloads.")
                StagingLocation(pick)
                val matchingConflicts = remember(plan) { plan.groupingBy { it.item.kind to it.options }.eachCount() }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(plan, key = { it.item.id }) { row ->
                        Panel {
                            selection.ItemDetails(row.item, row)
                            Detail(row.reason)
                            Row {
                                row.options.forEach { option ->
                                    FilterChip(
                                        choices[row.item.id] == option,
                                        { choices[row.item.id] = option },
                                        {
                                            Text(
                                                if (option == Decision.BOTH) "Keep both (.restored)"
                                                else option.label
                                            )
                                        },
                                        enabled = !busy,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                            }
                            if (
                                Decision.REPLACE in row.options &&
                                matchingConflicts.getValue(row.item.kind to row.options) > 1
                            ) {
                                TextButton(
                                    {
                                        val decision = choices.getValue(row.item.id)
                                        plan
                                            .filter {
                                                it.item.kind == row.item.kind &&
                                                    it.options == row.options
                                            }
                                            .forEach { choices[it.item.id] = decision }
                                    },
                                    enabled = !busy,
                                ) {
                                    Text("Apply to matching conflicts")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun StagingLocation(pick: () -> Path?) {
        Detail("Staging location  •  ${stagingDirectory ?: "System temporary directory"}")
        Row {
            OutlinedButton({ pick()?.let { stagingDirectory = it } }, enabled = !busy) {
                Text("Choose staging directory")
            }
            if (stagingDirectory != null) TextButton({ stagingDirectory = null }, enabled = !busy) {
                Text("Use system temporary directory")
            }
        }
    }

    @Composable
    fun Bar(engine: RestoreEngine, scope: CoroutineScope, enabled: Boolean, close: () -> Unit) {
        val event by progress.collectAsState()
        val plan = review
        val source = snapshot
        val step =
            when {
                finished -> if (busy) 3 else 4
                plan != null -> 2
                source != null -> 1
                else -> 0
            }
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
            WizardSteps(steps, step, finished && !busy)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Detail("Step ${step + 1} of ${steps.size}  •  ${steps[step]}")
                Spacer(Modifier.weight(1f))
                if (busy) TextButton({ job?.cancel() }) { Text("Cancel operation") }
                else if (finished) {
                    TextButton({
                        reset()
                        close()
                    }) {
                        Text("Finish")
                    }
                    OutlinedButton({
                        queue = null
                        review = null
                        message = ""
                    }) {
                        Text("Review again")
                    }
                } else {
                    TextButton({
                        reset()
                        close()
                    }) {
                        Text("Cancel")
                    }
                    OutlinedButton(
                        {
                            if (plan != null) review = null else reset()
                            message = ""
                        },
                        enabled = enabled && source != null,
                    ) {
                        Text("Back")
                    }
                    if (source != null && plan == null)
                        Button(
                            {
                                val items = source.items.filter { it.id in selection.selected }
                                run(scope) {
                                    val assessed = engine.review(items, stagingDirectory) { progress.value = it }
                                    choices.clear()
                                    assessed.forEach { choices[it.item.id] = it.options.first() }
                                    assessments = assessed.associateBy { it.item.id }
                                    review = assessed
                                }
                            },
                            enabled = enabled && selection.selected.isNotEmpty(),
                        ) {
                            Text("Check compatibility")
                        }
                    if (plan != null)
                        Button(
                            {
                                val decisions = choices.toMap()
                                val execution =
                                    ExecutionQueue(
                                        plan.map { row ->
                                            val item = row.item
                                            QueueItem(
                                                item.id,
                                                when (item.kind) {
                                                    Kind.APK -> QueueKind.APPLICATION
                                                    Kind.FILE -> QueueKind.FILE
                                                    Kind.DIRECTORY -> QueueKind.FOLDER
                                                },
                                                item.parts.sumOf { it.part.size },
                                                if (item.kind == Kind.APK)
                                                    item.parts.map {
                                                        QueueComponent(it.part.path, it.part.size)
                                                    }
                                                else emptyList(),
                                            )
                                        },
                                        "Restore",
                                    )
                                queue = execution
                                run(scope) {
                                    engine.execute(
                                        plan,
                                        decisions,
                                        { progress.value = it },
                                        {},
                                        execution::accept,
                                        stagingDirectory,
                                    )
                                    execution.finish(ExecutionStatus.VERIFIED, "Restore finished")
                                }
                            },
                            enabled = enabled && choices.values.any { it != Decision.SKIP },
                        ) {
                            Text("Confirm restore")
                        }
                }
            }
            event?.let { p ->
                Detail(
                    "${p.phase}  •  ${p.item}" +
                        if (p.total > 0) "  •  ${p.completed}/${p.total} items" else ""
                )
                val elapsed by
                    produceState(0L, startedAt) {
                        while (true) {
                            value = (System.nanoTime() - startedAt) / 1_000_000_000
                            delay(1000)
                        }
                    }
                Detail("Elapsed ${formatDuration(elapsed)}")
                if (p.bytes != null && p.size != null) {
                    val bytes = requireNotNull(p.bytes)
                    val size = requireNotNull(p.size)
                    val rate = p.bytesPerSecond?.takeIf { it > 0 }
                    Detail(
                        "${formatSize(bytes)} / ${formatSize(size)}" +
                            (rate?.let {
                                "  •  ${formatSize(it)}/s  •  ETA ${formatDuration((size - bytes) / it)}"
                            } ?: "")
                    )
                    if (size > 0)
                        LinearProgressIndicator(
                            progress = { bytes.toFloat() / size },
                            modifier = Modifier.fillMaxWidth(),
                        )
                } else LinearProgressIndicator(Modifier.fillMaxWidth())
                if (p.total > 0)
                    LinearProgressIndicator(
                        progress = { p.completed.toFloat() / p.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
            }
        }
    }

    private fun reset() {
        snapshot = null
        selection.reset()
        assessments = emptyMap()
        review = null
        queue = null
        choices.clear()
        stagingDirectory = null
        message = ""
    }
}
