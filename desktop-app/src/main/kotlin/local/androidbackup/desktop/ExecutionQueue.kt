package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import local.androidbackup.core.OperationReport
import local.androidbackup.core.ReportItemKind
import local.androidbackup.core.ReportRow
import local.androidbackup.core.ReportWarning
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus
import local.androidbackup.core.ExecutionStatus.*

internal enum class QueueKind(val label: String) {
    APPLICATION("Application"),
    FILE("File"),
    FOLDER("Folder"),
}

internal data class QueueComponent(val id: String, val size: Long?)

internal data class QueueItem(
    val id: String,
    val kind: QueueKind,
    val size: Long?,
    val components: List<QueueComponent> = emptyList(),
)

internal data class Diagnostic(val time: LocalTime, val text: String)

internal data class ExecutionSnapshot(
    val diagnostics: List<Diagnostic> = emptyList(),
    val dropped: Int = 0,
    val active: String? = null,
    val lastPhase: Triple<String, String?, String>? = null,
    val outcome: ExecutionStatus? = null,
    val warningCount: Int = 0,
    val verifiedCount: Int = 0,
    val skippedCount: Int = 0,
) {
    fun append(text: String): ExecutionSnapshot {
        val full = diagnostics.size >= 400
        return copy(
            diagnostics =
                (if (full) diagnostics.drop(1) else diagnostics) +
                    Diagnostic(LocalTime.now(), text),
            dropped = dropped + if (full) 1 else 0,
        )
    }
}

/**
 * Milestones and byte updates are reduced before StateFlow delivery, so fast phases remain in the
 * log.
 */
internal class ExecutionQueue(val items: List<QueueItem>, private val operation: String) {
    val state = MutableStateFlow(ExecutionSnapshot().append("$operation started"))
    var follow by mutableStateOf(true)
    var showLog by mutableStateOf(false)
    var expanded by mutableStateOf(emptySet<String>())

    private val rows = items.associate { it.id to MutableStateFlow<ExecutionEvent?>(null) }
    private val parts =
        items
            .flatMap { item -> item.components.map { item.id to it.id } }
            .associateWith { MutableStateFlow<ExecutionEvent?>(null) }
    private val reused = items.associate { it.id to MutableStateFlow(0) }
    private val warnings = java.util.concurrent.ConcurrentHashMap<String, ReportWarning>()

    fun report(warningCount: Int): OperationReport = OperationReport(
        operation == "Backup", requireNotNull(state.value.outcome), warningCount,
        items.map { ReportRow(ReportItemKind.valueOf(it.kind.name), row(it.id).value?.status, warnings[it.id]) },
    )

    private var lastByteUpdate = 0L

    fun row(id: String) = rows.getValue(id)

    fun part(id: String, component: String) = parts.getValue(id to component)

    fun reusedCount(id: String) = reused.getValue(id)

    // The engine sends ordered events for one active item at a time.
    fun accept(event: ExecutionEvent) {
        event.warning?.let { warning ->
            warnings[event.item] = when {
                warning.startsWith("Signing certificate") -> ReportWarning.SIGNATURE
                warning.startsWith("Final recheck") -> ReportWarning.METADATA
                warning.contains("modification time") -> ReportWarning.TIMESTAMP
                warning.startsWith("Skipped") -> ReportWarning.EXCLUDED
                else -> ReportWarning.OTHER
            }
        }
        val item = rows.getValue(event.item)
        val part = event.component?.let { parts[event.item to it] }
        val key = Triple(event.item, event.component, event.phase)
        val previous = state.value
        val changedPhase = key != previous.lastPhase
        if (event.bytes != null) {
            val now = System.nanoTime()
            if (!changedPhase && event.bytes != event.total && now - lastByteUpdate < 100_000_000)
                return
            lastByteUpdate = now
        }
        if (part != null) {
            val reuseChange =
                (if (event.status == REUSED) 1 else 0) -
                    (if (part.value?.status == REUSED) 1 else 0)
            if (reuseChange != 0) reusedCount(event.item).update { it + reuseChange }
            part.value = event
        }
        val priorStatus = item.value?.status
        item.value =
            when {
                event.component != null && event.status == VERIFIED ->
                    event.copy(status = VERIFYING, phase = "Awaiting snapshot commit")
                event.component != null && event.status == REUSED -> event
                event.component != null && event.status == QUEUED -> item.value
                else -> event
            }
        if (!changedPhase && event.warning == null) return
        state.update { snapshot ->
            val terminal = event.component == null && event.status in setOf(VERIFIED, SKIPPED)
            val next =
                snapshot.copy(
                    active = if (terminal) snapshot.active else event.item,
                    lastPhase = key,
                    verifiedCount =
                        snapshot.verifiedCount +
                            if (terminal && event.status == VERIFIED && priorStatus != VERIFIED) 1
                            else 0,
                    skippedCount =
                        snapshot.skippedCount +
                            if (terminal && event.status == SKIPPED && priorStatus != SKIPPED) 1
                            else 0,
                )
            if (event.warning != null)
                next
                    .copy(warningCount = next.warningCount + 1)
                    .append("Warning • ${displayItem(event)} • ${event.warning}")
            else next.append("${event.phase} • ${displayItem(event)}")
        }
    }

    fun finish(outcome: ExecutionStatus, message: String) {
        state.update { it.copy(outcome = outcome).append(message) }
    }

    private fun displayItem(event: ExecutionEvent) =
        listOfNotNull(event.item, event.component?.substringAfterLast('/')).joinToString(" / ")
}

private val logTime = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
internal fun ExecutionQueueView(
    queue: ExecutionQueue,
    modifier: Modifier,
    badge: (String) -> AppBadge? = { null },
) {
    val state by queue.state.collectAsState()
    val list = rememberLazyListState()
    val log = rememberLazyListState()
    val active = state.active
    val index = remember(queue, active) { queue.items.indexOfFirst { it.id == active } }
    LaunchedEffect(queue.follow, index, state.outcome) {
        if (queue.follow && index >= 0 && state.outcome == null) {
            val layout = list.layoutInfo
            val visible = layout.visibleItemsInfo.firstOrNull { it.index == index }
            if (
                visible == null ||
                    visible.offset < layout.viewportStartOffset ||
                    visible.offset + visible.size > layout.viewportEndOffset
            )
                list.scrollToItem(index)
        }
    }
    LaunchedEffect(queue.showLog, state.diagnostics.lastOrNull()) {
        if (queue.showLog && state.diagnostics.isNotEmpty())
            log.scrollToItem(state.diagnostics.lastIndex)
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Heading("Operation queue")
            Spacer(Modifier.weight(1f))
            Toggle("Follow active item", queue.follow) { queue.follow = it }
        }
        LazyColumn(
            Modifier.weight(1f),
            state = list,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(queue.items, key = { it.id }) { item ->
                val itemEvent by queue.row(item.id).collectAsState()
                val reused by queue.reusedCount(item.id).collectAsState()
                val status = itemEvent.statusAfter(state.outcome)
                val components = item.components
                val appBadge = badge(item.id)
                val expanded = item.id in queue.expanded
                Panel {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (item.kind == QueueKind.APPLICATION) AppIcon(item.id, appBadge)
                        Column(Modifier.weight(1f)) {
                            Heading(appBadge?.name ?: item.id)
                            if (appBadge?.name != null) Detail(item.id)
                            Detail(
                                listOfNotNull(item.kind.label, item.size?.let(::formatSize))
                                    .joinToString("  •  ")
                            )
                        }
                        Text(
                            if (
                                state.outcome == FAILED &&
                                    status in setOf(TRANSFERRING, VERIFYING, REUSED)
                            )
                                "Incomplete"
                            else status.label,
                            style = MaterialTheme.typography.labelLarge,
                            color =
                                if (status == FAILED) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (reused > 0) Detail("$reused reused")
                    if (
                        state.outcome == null &&
                            active == item.id &&
                            status in setOf(TRANSFERRING, VERIFYING)
                    ) {
                        val current = requireNotNull(itemEvent)
                        Detail(current.phase)
                        ItemProgress(current)
                    } else if (status == VERIFIED) itemEvent?.let { Detail(it.phase) }
                    if (components.isNotEmpty() && item.kind != QueueKind.FILE) {
                        TextButton({
                            queue.expanded =
                                if (expanded) queue.expanded - item.id else queue.expanded + item.id
                        }) {
                            Text(
                                "${if (expanded) "Hide" else "Show"} ${components.size} ${if (item.kind == QueueKind.APPLICATION) "APK components" else "entries"}"
                            )
                        }
                        if (expanded) {
                            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp)) {
                                items(components, key = { it.id }) { part ->
                                    val event by queue.part(item.id, part.id).collectAsState()
                                    val componentEvent = event
                                    val partStatus =
                                        if (status == VERIFIED && componentEvent?.status != REUSED)
                                            VERIFIED
                                        else componentEvent.statusAfter(state.outcome)
                                    Detail(
                                        listOfNotNull(
                                                part.id.substringAfterLast('/'),
                                                part.size?.let(::formatSize),
                                                partStatus.label,
                                            )
                                            .joinToString("  •  ")
                                    )
                                    if (
                                        state.outcome == null &&
                                            active == item.id &&
                                            partStatus in setOf(TRANSFERRING, VERIFYING) &&
                                            componentEvent != null
                                    )
                                        ItemProgress(componentEvent)
                                }
                            }
                        }
                    }
                }
            }
        }
        TextButton({ queue.showLog = !queue.showLog }) {
            Text(if (queue.showLog) "Hide diagnostic log" else "Show diagnostic log")
        }
        if (queue.showLog) {
            if (state.dropped > 0) Detail("${state.dropped} earlier log entries omitted")
            SelectionContainer {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 148.dp), state = log) {
                    items(state.diagnostics) { entry ->
                        Detail("${entry.time.format(logTime)}  ${entry.text}")
                    }
                }
            }
        }
    }
}

private fun ExecutionEvent?.statusAfter(outcome: ExecutionStatus?): ExecutionStatus {
    val status = this?.status ?: QUEUED
    if (outcome == CANCELLED && status in setOf(QUEUED, TRANSFERRING, VERIFYING)) return CANCELLED
    return status
}

@Composable
private fun ItemProgress(event: ExecutionEvent) {
    val total = event.total
    val bytes = event.bytes
    if (total != null && total > 0 && bytes != null) {
        Detail("${formatSize(bytes)} / ${formatSize(total)}")
        LinearProgressIndicator(
            progress = { (bytes.toFloat() / total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    } else LinearProgressIndicator(Modifier.fillMaxWidth())
}
