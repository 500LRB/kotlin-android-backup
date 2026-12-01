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
import kotlinx.coroutines.flow.update
import local.androidbackup.restore.*

internal class RestoreWizard {
    private var snapshot by mutableStateOf<Snapshot?>(null)
    private var selected by mutableStateOf(emptySet<String>())
    private var review by mutableStateOf<List<Assessment>?>(null)
    private val choices = mutableStateMapOf<String, Decision>()
    private val progress = MutableStateFlow<RestoreProgress?>(null)
    private val results = MutableStateFlow(emptyList<ItemResult>())
    private var job by mutableStateOf<Job?>(null)
    val busy
        get() = job != null

    private var message by mutableStateOf("")
    private var finished by mutableStateOf(false)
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
                    throw cancel
                } catch (failure: Exception) {
                    message = failure.message ?: "Restore operation failed."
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
            val plan = review
            if (message.isNotBlank()) Notice(message)
            if (finished) {
                val recorded by results.collectAsState()
                Heading(
                    when {
                        busy -> "Restoring selected items"
                        message.isBlank() -> "Restore complete"
                        recorded.any { it.outcome == "Verified" } -> "Partially completed"
                        else -> "Restore stopped"
                    }
                )
                Detail(
                    "${recorded.count { it.outcome == "Verified" }} verified  •  ${recorded.count { it.outcome == "Skipped" }} skipped  •  ${(plan?.size ?: 0) - recorded.size} without a verified or skipped result"
                )
                LazyColumn { items(recorded) { Detail("${it.outcome}  •  ${it.item}") } }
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
                Row {
                    TextButton({ selected = source.items.map { it.id }.toSet() }, enabled = !busy) {
                        Text("Select all")
                    }
                    TextButton({ selected = emptySet() }, enabled = !busy) {
                        Text("Clear selection")
                    }
                }
                LazyColumn {
                    items(source.items, key = { it.id }) { item ->
                        val size = formatSize(item.parts.sumOf { it.part.size })
                        Toggle(
                            "${item.kind.name.lowercase()}  •  ${item.id}  •  $size",
                            item.id in selected,
                        ) {
                            if (!busy) selected = if (it) selected + item.id else selected - item.id
                        }
                    }
                }
            } else {
                Heading("Review target changes")
                Detail(
                    "Files use the target profile’s public storage. Android installs each selected app with its complete APK set."
                )
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(plan, key = { it.item.id }) { row ->
                        Panel {
                            Heading(row.item.id)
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
                                    plan.count {
                                        it.item.kind == row.item.kind && it.options == row.options
                                    } > 1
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
                        finished = false
                        review = null
                        message = ""
                        results.value = emptyList()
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
                                val items = source.items.filter { it.id in selected }
                                run(scope) {
                                    val assessed = engine.review(items) { progress.value = it }
                                    choices.clear()
                                    assessed.forEach { choices[it.item.id] = it.options.first() }
                                    review = assessed
                                }
                            },
                            enabled = enabled && selected.isNotEmpty(),
                        ) {
                            Text("Check compatibility")
                        }
                    if (plan != null)
                        Button(
                            {
                                val decisions = choices.toMap()
                                finished = true
                                run(scope) {
                                    engine.execute(
                                        plan,
                                        decisions,
                                        { progress.value = it },
                                        { item -> results.update { it + item } },
                                    )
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
        selected = emptySet()
        review = null
        finished = false
        choices.clear()
        message = ""
        results.value = emptyList()
    }
}
