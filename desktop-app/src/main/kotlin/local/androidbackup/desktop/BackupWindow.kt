package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.nio.file.Path
import javax.swing.JFileChooser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import local.androidbackup.backup.*
import local.androidbackup.core.Inspection

private fun selectionRoots(items: Set<Choice>): List<Choice> {
    val roots = items.filter { it.directory }.map { it.id }.toSet()
    return items.filter { item ->
        generateSequence(item.id.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
            .takeWhile(String::isNotEmpty)
            .none { it in roots }
    }
}

internal class BackupWorkflow(val source: BackupSource, private val info: Inspection) {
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
internal fun BackupWindow(flow: BackupWorkflow, close: () -> Unit) {
    Window(
        onCloseRequest = close,
        title = "New backup",
        state = rememberWindowState(width = 860.dp, height = 660.dp),
    ) {
        BackupContent(flow, close) {
            val chooser = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
            if (chooser.showOpenDialog(window) == JFileChooser.APPROVE_OPTION)
                chooser.selectedFile.toPath()
            else null
        }
    }
}

@Composable
internal fun BackupContent(flow: BackupWorkflow, close: () -> Unit, pickDirectory: () -> Path?) {
    val scope = rememberCoroutineScope()
    var category by remember { mutableStateOf("User apps") }
    var rows by remember { mutableStateOf(emptyList<Choice>()) }
    var selected by remember { mutableStateOf(emptySet<Choice>()) }
    var query by remember { mutableStateOf("") }
    var descending by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf("Name") }
    var selectedOnly by remember { mutableStateOf(false) }
    val details = remember { mutableStateMapOf<Choice, ItemInfo>() }
    var destination by remember { mutableStateOf<Path?>(null) }
    var review by remember { mutableStateOf<BackupPlan?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<BackupResult?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val selectedRoots = remember(selected) { selectionRoots(selected) }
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
    LaunchedEffect(category) {
        rows = emptyList()
        runTask { rows = flow.source.inventory(category) }
    }
    MaterialTheme(typography = desktopTypography) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Heading("Directory backup")
                Detail(
                    "Device ${flow.source.session.serial}  •  Android user ${flow.source.user}  •  Standard ADB"
                )
                if (result != null) {
                    Heading(
                        if (result!!.warnings.isEmpty()) "Completed and verified"
                        else "Completed with warnings"
                    )
                    Text(result!!.directory.toString())
                    result!!.warnings.take(5).forEach { Detail(it) }
                    Button(close) { Text("Close") }
                } else if (review == null) {
                    var menu by remember { mutableStateOf(false) }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box {
                            OutlinedButton({ menu = true }, enabled = !busy) { Text(category) }
                            DropdownMenu(menu, { menu = false }) {
                                (listOf("User apps", "System apps") + flow.source.folders).forEach {
                                    DropdownMenuItem(
                                        { Text(it) },
                                        {
                                            menu = false
                                            category = it
                                        },
                                    )
                                }
                            }
                        }
                        var sorting by remember { mutableStateOf(false) }
                        Box {
                            OutlinedButton({ sorting = true }) { Text("Sort by $sort") }
                            DropdownMenu(sorting, { sorting = false }) {
                                listOf("Name", "Size", "Version").forEach { field ->
                                    DropdownMenuItem(
                                        { Text(field) },
                                        {
                                            sort = field
                                            sorting = false
                                        },
                                    )
                                }
                            }
                        }
                        TextButton({ descending = !descending }) {
                            Text(if (descending) "Descending" else "Ascending")
                        }
                        OutlinedButton(
                            { runTask { rows = flow.source.inventory(category) } },
                            enabled = !busy,
                        ) {
                            Text("Refresh")
                        }
                    }
                    OutlinedTextField(
                        query,
                        { query = it },
                        label = { Text("Search packages or files") },
                        singleLine = true,
                    )
                    val matches =
                        rows.filter {
                            it.id.contains(query, true) && (!selectedOnly || it in selected)
                        }
                    fun metric(c: Choice) =
                        if (sort == "Size") details[c]?.size
                        else details[c]?.version?.toLongOrNull()
                    val ordered =
                        if (sort == "Name") matches.sortedBy { it.id }
                        else matches.filter { metric(it) != null }.sortedBy(::metric)
                    val visible =
                        (if (descending) ordered.asReversed() else ordered) +
                            (if (sort == "Name") emptyList()
                            else matches.filter { metric(it) == null })
                    Row {
                        TextButton({ selected = selected + visible }, enabled = !busy) {
                            Text("Select visible")
                        }
                        TextButton({ selected = emptySet() }, enabled = !busy) {
                            Text("Clear selection")
                        }
                        TextButton({ selectedOnly = !selectedOnly }) {
                            Text(if (selectedOnly) "Show all" else "Selected only")
                        }
                        TextButton(
                            {
                                runTask {
                                    for (item in matches) details[item] = flow.source.describe(item)
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text("Load sizes and versions")
                        }
                    }
                    LazyColumn(Modifier.weight(1f)) {
                        items(visible) { item ->
                            Toggle(
                                if (item.directory) "Folder • ${item.id}" else item.id,
                                item in selected,
                            ) {
                                if (!busy) selected = if (it) selected + item else selected - item
                            }
                            details[item]?.let {
                                Detail(
                                    listOfNotNull(
                                            it.versionName,
                                            "${it.files.size} files",
                                            "${it.size} bytes",
                                        )
                                        .joinToString("  •  ")
                                )
                            }
                        }
                    }
                    Detail(
                        "${selectedRoots.sumOf { details[it]?.size ?: 0L }} known bytes  •  ${selectedRoots.count { it !in details }} items of unknown size"
                    )
                    OutlinedButton({ pickDirectory()?.let { destination = it } }, enabled = !busy) {
                        Text(destination?.toString() ?: "Choose destination directory")
                    }
                    Button(
                        { runTask { review = flow.review(selected) } },
                        enabled = !busy && selected.isNotEmpty() && destination != null,
                    ) {
                        Text("Review ${selected.size} selected items")
                    }
                } else {
                    val plan = review!!
                    Text("Destination  •  $destination")
                    Detail(
                        "Unencrypted directory • APKs include package-manager splits. Shared folders exclude hidden entries, cache folders and links. Private app data is excluded."
                    )
                    LazyColumn(Modifier.weight(1f)) {
                        items(plan.items) { c ->
                            Heading(c.choice.id)
                            if (c.choice.category.endsWith("apps"))
                                Detail(
                                    "Version ${c.versionName ?: "unknown"}  •  Code ${c.version ?: "unknown"}"
                                )
                            if (c.directories.isNotEmpty())
                                Detail("${c.directories.size} directories, including empty folders")
                            c.parts.forEach { Detail("${it.path}  •  ${it.size} bytes") }
                        }
                    }
                    Row {
                        OutlinedButton({ review = null }, enabled = !busy) { Text("Back") }
                        Button(
                            {
                                runTask {
                                    result = flow.execute(destination!!, plan) { events.value = it }
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text("Confirm and back up")
                        }
                    }
                }
                if (busy) {
                    Detail(
                        progress?.let {
                            "${it.phase} • ${it.item} • ${it.bytes} / ${it.total} bytes"
                        } ?: "Reading device…"
                    )
                    val status = progress
                    if (status == null || status.total == 0L)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    else {
                        LinearProgressIndicator(
                            progress = { status.bytes.toFloat() / status.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Detail(
                            listOfNotNull(
                                    "${status.completed}/${status.count} files",
                                    "${status.elapsedSeconds}s elapsed",
                                    status.speed?.let { "$it bytes/s" },
                                    status.itemEtaSeconds?.let { "$it s remaining in file" },
                                )
                                .joinToString("  •  ")
                        )
                    }
                    TextButton({ job?.cancel() }) { Text("Cancel operation") }
                }
                if (message.isNotBlank()) Notice(message)
            }
        }
    }
}
