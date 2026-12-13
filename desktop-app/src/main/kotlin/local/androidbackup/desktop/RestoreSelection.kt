package local.androidbackup.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.androidbackup.restore.*

internal fun RestoreItem.loadBadge(parse: (java.nio.file.Path) -> AppBadge? = ::readApkBadge): AppBadge? {
    preview?.let { return it.badge() }
    val base = parts.firstOrNull { it.part.path.endsWith("/base.apk") } ?: parts.singleOrNull()
    return base?.let { runCatching { parse(it.file) }.getOrNull() }
}

internal class RestoreSelection {
    var selected by mutableStateOf(emptySet<String>())
        private set

    private var expanded by mutableStateOf(emptySet<String>())
    private var collapsed by mutableStateOf(emptySet<String>())
    private var query by mutableStateOf("")
    private var sort by mutableStateOf(Sort.NAME)
    private var descending by mutableStateOf(false)
    private var selectedOnly by mutableStateOf(false)
    private val badges = mutableStateMapOf<String, AppBadge?>()

    fun badge(id: String): AppBadge? = badges[id]

    fun reset() {
        selected = emptySet()
        expanded = emptySet()
        collapsed = emptySet()
        query = ""
        sort = Sort.NAME
        descending = false
        selectedOnly = false
        badges.clear()
    }

    private fun RestoreItem.size() = parts.sumOf { it.part.size }

    @Composable
    fun Content(
        snapshot: Snapshot,
        assessments: Map<String, Assessment>,
        enabled: Boolean,
        modifier: Modifier,
    ) {
        val groups =
            remember(snapshot) {
                snapshot.items
                    .groupBy { it.category }
                    .entries
                    .sortedWith(
                        compareBy<Map.Entry<String, List<RestoreItem>>> {
                                when (it.key) {
                                    "User apps" -> 0
                                    "System apps" -> 1
                                    else -> 2
                                }
                            }
                            .thenBy { it.key }
                    )
            }
        val filter = query.trim()
        LaunchedEffect(snapshot, enabled) {
            if (enabled)
                for (item in snapshot.items.filter { it.kind == Kind.APK && it.id !in badges }) {
                    badges[item.id] = withContext(Dispatchers.IO) { item.loadBadge() }
                }
        }

        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Search apps or files") },
                )
                var open by remember { mutableStateOf(false) }
                Box {
                    TextButton({ open = true }) { Text("Sort by ${sort.label}") }
                    DropdownMenu(open, { open = false }) {
                        Sort.entries.forEach { key ->
                            DropdownMenuItem(
                                { Text(key.label) },
                                {
                                    sort = key
                                    open = false
                                },
                            )
                        }
                    }
                }
                TextButton({ descending = !descending }) {
                    Text(if (descending) "Descending" else "Ascending")
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton({ selectedOnly = !selectedOnly }) {
                    Text(if (selectedOnly) "Show all" else "Selected only")
                }
                TextButton({ selected = emptySet() }, enabled = enabled && selected.isNotEmpty()) {
                    Text("Clear selection")
                }
                Detail(
                    "${selected.size} selected  •  ${formatSize(snapshot.items.filter { it.id in selected }.sumOf { it.size() })}"
                )
            }

            LazyColumn(
                Modifier.weight(1f).testTag("restore-categories"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for ((category, rows) in groups) {
                    val open =
                        category in expanded ||
                            (category !in collapsed &&
                                (category == groups.first().key ||
                                    filter.isNotEmpty() ||
                                    selectedOnly))
                    val ids = rows.map { it.id }
                    val count = ids.count { it in selected }
                    val state =
                        when (count) {
                            0 -> ToggleableState.Off
                            ids.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                    item(key = "category/$category") {
                        val label =
                            when (category) {
                                "DCIM" -> "Camera photos and videos"
                                "Download" -> "Downloads"
                                "Movies" -> "Videos"
                                else -> category
                            }
                        val states = rows.map { availability(it, assessments[it.id]) }
                        CategoryHeader(
                            label,
                            adbCapability(states.distinct().singleOrNull()),
                            true,
                            open,
                            "${rows.size} in snapshot",
                            count,
                            formatSize(rows.filter { it.id in selected }.sumOf { it.size() }),
                            state,
                            enabled,
                            toggle = {
                                if (open) {
                                    expanded -= category
                                    collapsed += category
                                } else {
                                    expanded += category
                                    collapsed -= category
                                }
                            },
                            toggleAll = {
                                selected =
                                    if (count == ids.size) selected - ids.toSet()
                                    else selected + ids
                            },
                        )
                    }
                    if (open) {
                        val visible =
                            rows.filter {
                                (!selectedOnly || it.id in selected) &&
                                    (it.id.contains(filter, true) ||
                                        badges[it.id]?.name?.contains(filter, true) == true)
                            }
                        val comparator =
                            when (sort) {
                                Sort.NAME ->
                                    compareBy<RestoreItem, String>(String.CASE_INSENSITIVE_ORDER) {
                                        badges[it.id]?.name ?: it.id.substringAfterLast('/')
                                    }
                                Sort.PACKAGE -> compareBy { it.id }
                                Sort.SIZE -> compareBy { it.size() }
                                Sort.VERSION -> compareBy { it.version }
                            }.thenBy { it.id }
                        if (visible.isEmpty()) item { Detail("No matching items.") }
                        items(
                            visible.sortedWith(
                                if (descending) comparator.reversed() else comparator
                            ),
                            key = { it.id },
                        ) { entry ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    ItemDetails(entry, assessments[entry.id])
                                }
                                SelectionToggle(
                                    if (entry.kind == Kind.APK) "APK" else "Include",
                                    "Select ${entry.id}",
                                    entry.id in selected,
                                    enabled,
                                ) {
                                    selected = if (it) selected + entry.id else selected - entry.id
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }

    @Composable
    fun ItemDetails(item: RestoreItem, assessment: Assessment?) {
        val badge = badges[item.id]
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (item.kind == Kind.APK) AppIcon(item.id, badge)
            Column {
                Text(badge?.name ?: item.id, style = MaterialTheme.typography.titleSmall)
                if (badge?.name != null) Detail(item.id)
                if (item.kind == Kind.APK)
                    Detail(
                        "Version ${item.versionName ?: "unknown"}  •  Code ${item.version ?: "unknown"}"
                    )
                val caption =
                    when (item.kind) {
                        Kind.APK -> "${item.parts.size} APKs  •  ${formatSize(item.size())}"
                        Kind.FILE -> formatSize(item.size())
                        Kind.DIRECTORY -> "Folder"
                    }
                Detail(caption)
                CapabilityBadge(adbCapability(availability(item, assessment)))
                if (assessment == null && availability(item, null) == false)
                    Detail("APK signing evidence is missing.")
                if (assessment == null && availability(item, null) == null)
                    Detail("Compatibility checked in review.")
            }
        }
    }

    private fun availability(item: RestoreItem, assessment: Assessment?): Boolean? =
        assessment?.options?.any { it != Decision.SKIP }
            ?: if (item.kind == Kind.APK && item.parts.any { it.signers.isEmpty() }) false else null
}
