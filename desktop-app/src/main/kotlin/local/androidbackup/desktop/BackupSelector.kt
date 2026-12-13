package local.androidbackup.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.androidbackup.backup.Choice
import local.androidbackup.backup.REMOVABLE
import local.androidbackup.backup.ItemInfo
import local.androidbackup.core.Access
import local.androidbackup.core.Availability
import local.androidbackup.core.Capability

private const val USER_APPS = "User apps"
private const val SYSTEM_APPS = "System apps"
private const val PRIVATE_DATA = "Private app-data backup is not implemented."

internal val Choice.isApp: Boolean
    get() = category == USER_APPS || category == SYSTEM_APPS

internal fun adbCapability(available: Boolean?) =
    Capability(
        Access.ADB,
        when (available) {
            true -> Availability.AVAILABLE
            false -> Availability.UNAVAILABLE
            null -> Availability.UNKNOWN
        },
        "",
    )

private data class BackupCategory(
    val label: String,
    val inventory: String? = null,
    val access: Access = Access.ADB,
    val limitation: String,
)

private val categories =
    listOf(
        BackupCategory(USER_APPS, USER_APPS, limitation = "APK files and accessible splits"),
        BackupCategory(SYSTEM_APPS, SYSTEM_APPS, limitation = "APK export only"),
        BackupCategory("Application data", access = Access.ROOT, limitation = PRIVATE_DATA),
        BackupCategory(
            "Shared application files",
            limitation = "The shared app-file provider is not implemented.",
        ),
        BackupCategory(
            "Android/media",
            limitation = "The Android/media provider is not implemented.",
        ),
        BackupCategory(
            "Android/data and OBB",
            limitation = "Access varies by Android version. This provider is not implemented.",
        ),
        BackupCategory("Camera photos and videos", "DCIM", limitation = "Public DCIM folder"),
        BackupCategory("Pictures", "Pictures", limitation = "Public Pictures folder"),
        BackupCategory("Videos", "Movies", limitation = "Public Movies folder"),
        BackupCategory("Music", "Music", limitation = "Public Music folder"),
        BackupCategory("Downloads", "Download", limitation = "Public Download folder"),
        BackupCategory("Documents", "Documents", limitation = "Public Documents folder"),
        BackupCategory(
            "Other shared storage",
            limitation = "Only the listed public folders are supported.",
        ),
        BackupCategory(
            "SD card files", REMOVABLE,
            limitation = "Public folders on mounted, profile-confirmed volumes",
        ),
        BackupCategory(
            "Contacts",
            access = Access.COMPANION,
            limitation = "A companion provider with contacts permission is planned.",
        ),
        BackupCategory(
            "Calendars",
            access = Access.COMPANION,
            limitation = "A companion provider with calendar permission is planned.",
        ),
        BackupCategory(
            "Messages",
            access = Access.UNKNOWN,
            limitation = "No implemented provider. Android permissions and roles vary.",
        ),
        BackupCategory(
            "Call history",
            access = Access.UNKNOWN,
            limitation = "No implemented provider. Android permissions and roles vary.",
        ),
        BackupCategory(
            "System settings",
            access = Access.UNKNOWN,
            limitation = "Per-setting backup providers are not implemented.",
        ),
        BackupCategory(
            "Device information",
            limitation =
                "Copy the report from Device information. Standalone snapshot selection is not implemented.",
        ),
        BackupCategory(
            "Package inventory",
            limitation =
                "Browse installed packages above. Inventory-only snapshots are not implemented.",
        ),
    )

internal enum class Sort(val label: String) {
    NAME("Name"),
    PACKAGE("Package ID or path"),
    SIZE("Size"),
    VERSION("Version"),
}

private data class InventoryResult(val rows: List<Choice>, val error: String? = null)

internal class BackupSelection {
    var selected by mutableStateOf(emptySet<Choice>())
    private val details = mutableStateMapOf<Choice, ItemInfo>()
    private val badges = mutableStateMapOf<Choice, AppBadge?>()
    private val requested = mutableSetOf<Choice>()
    private val errors = mutableStateMapOf<Choice, String>()

    internal fun badge(item: Choice) = badges[item]

    private val metadata = Mutex()
    private var expanded by mutableStateOf(setOf(USER_APPS))
    private var query by mutableStateOf("")
    private var descending by mutableStateOf(false)
    private var selectedOnly by mutableStateOf(false)
    private var sort by mutableStateOf(Sort.NAME)
    private val inventories = mutableStateMapOf<String, InventoryResult>()
    private var refresh by mutableIntStateOf(0)

    suspend fun describe(flow: BackupWorkflow, item: Choice) =
        metadata.withLock {
            val fetch = item.isApp && item in selected && item !in requested && (badges[item] == null || badges[item]?.provisional == true)
            if (item in errors || (item in details && (!item.isApp || item in badges) && !fetch))
                return@withLock
            val info =
                try {
                    details[item] ?: withContext(Dispatchers.IO) { flow.source.describe(item) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    errors[item] = failure.message ?: "Item metadata could not be read."
                    return@withLock
                }
            details[item] = info
            if (item.isApp) {
                val selectedForPreview = fetch && item in selected
                badges[item] = flow.previews.load(item, info.version, info.files, selected = selectedForPreview)
                if (selectedForPreview) requested.add(item)
            }
        }

    fun estimate(items: Collection<Choice>): String {
        val roots = selectionRoots(items)
        if (roots.isEmpty()) return "0 B"
        val known = roots.mapNotNull(details::get)
        return when {
            known.isEmpty() -> "Size unknown"
            known.size == roots.size -> formatSize(known.sumOf { it.size })
            else -> "${formatSize(known.sumOf { it.size })} + ${roots.size - known.size} unknown"
        }
    }

    @Composable
    fun Content(
        flow: BackupWorkflow,
        busy: Boolean,
        modifier: Modifier,
        loadDetails: (List<Choice>) -> Unit,
    ) {
        var sortMenu by remember { mutableStateOf(false) }
        LaunchedEffect(flow, expanded, refresh) {
            for (key in expanded) {
                if (key in inventories) continue
                val inventory =
                    try {
                        InventoryResult(withContext(Dispatchers.IO) { flow.source.inventory(key) })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        InventoryResult(
                            emptyList(),
                            failure.message ?: "Could not list this category.",
                        )
                    }
                inventories[key] = inventory
                if (inventory.error == null) {
                    val refreshed = inventory.rows.toSet()
                    selected =
                        selected.filterTo(mutableSetOf()) { it.category != key || it in refreshed }
                }
            }
        }
        // Refresh source metadata for cached apps even if their rows are off screen, so
        // searching by a saved label works without scrolling the entire inventory.
        for (category in listOf(USER_APPS, SYSTEM_APPS)) {
            val inventory = inventories[category] ?: continue
            LaunchedEffect(flow, inventory, busy, refresh) {
                if (!busy) for (item in flow.previews.candidates(inventory.rows)) describe(flow, item)
            }
        }
        LaunchedEffect(flow, busy, refresh) {
            if (!busy) snapshotFlow { selected }.collect { choices ->
                for (item in choices) if (item.isApp && item in selected) describe(flow, item)
            }
        }
        val filter = query.trim()
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.weight(1f),
                    label = { Text("Search apps or files") },
                    singleLine = true,
                )
                Box {
                    TextButton({ sortMenu = true }) { Text("Sort by ${sort.label}") }
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        Sort.entries.forEach { order ->
                            DropdownMenuItem(
                                { Text(order.label) },
                                {
                                    sort = order
                                    sortMenu = false
                                },
                            )
                        }
                    }
                }
                TextButton({ descending = !descending }) {
                    Text(if (descending) "Descending" else "Ascending")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ selectedOnly = !selectedOnly }) {
                    Text(if (selectedOnly) "Show all" else "Selected only")
                }
                TextButton({ selected = emptySet() }, enabled = !busy && selected.isNotEmpty()) {
                    Text("Deselect all")
                }
                TextButton(
                    {
                        selected = emptySet()
                        selectedOnly = false
                        query = ""
                        sort = Sort.NAME
                        descending = false
                    },
                    enabled = !busy,
                ) {
                    Text("Reset selection")
                }
                val unlabelled =
                    listOf(USER_APPS, SYSTEM_APPS)
                        .filter { it in expanded }
                        .flatMap { inventories[it]?.rows.orEmpty() }
                        .filter { it !in badges && it !in errors }
                TextButton(
                    { loadDetails(unlabelled) },
                    enabled = !busy && unlabelled.isNotEmpty(),
                ) {
                    Text("Load app details")
                }
                TextButton(
                    {
                        inventories.clear()
                        details.clear()
                        badges.clear()
                        requested.clear()
                        errors.clear()
                        refresh++
                    },
                    enabled = !busy,
                ) {
                    Text("Refresh")
                }
            }
            LazyColumn(
                Modifier.weight(1f).testTag("backup-categories"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (category in categories) {
                    val key = category.inventory
                    val inventory = inventories[key]
                    val rows = inventory?.rows.orEmpty()
                    val checked = selected.filter { it.category == key }
                    val open = key in expanded
                    val selectable = rows.filterNot(errors::containsKey)
                    val allSelected = selectable.isNotEmpty() && selectable.all { it in selected }
                    val state =
                        when {
                            checked.isEmpty() -> ToggleableState.Off
                            allSelected -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                    item(key = category.label) {
                        val availability =
                            when {
                                key == null || inventory?.error != null -> Availability.UNAVAILABLE
                                inventory != null -> Availability.AVAILABLE
                                else -> Availability.UNKNOWN
                            }
                        CategoryHeader(
                            category.label,
                            Capability(category.access, availability, category.limitation),
                            key != null,
                            open,
                            inventory?.error
                                ?: if (open && inventory == null) "Reading device…"
                                else category.limitation,
                            checked.size,
                            estimate(checked),
                            state,
                            !busy && (selectable.isNotEmpty() || checked.isNotEmpty()),
                            toggle = {
                                if (key != null)
                                    expanded = if (open) expanded - key else expanded + key
                            },
                            toggleAll = {
                                selected =
                                    if (allSelected || selectable.isEmpty())
                                        selected - checked.toSet()
                                    else selected + selectable
                            },
                        )
                    }
                    if (open) {
                        val matches =
                            rows.filter { item ->
                                (!selectedOnly || item in selected) &&
                                    (item.id.contains(filter, true) ||
                                        badge(item)?.name?.contains(filter, true) == true)
                            }
                        val ordered = order(matches)
                        if (inventory != null && inventory.error == null && ordered.isEmpty()) {
                            item {
                                Text(
                                    if (rows.isEmpty()) "No items in this category."
                                    else "No matching items.",
                                    Modifier.padding(start = 20.dp),
                                )
                            }
                        }
                        items(ordered, key = { it }) { item ->
                            if (item.isApp)
                                LaunchedEffect(flow, item, refresh, busy) {
                                    if (!busy) describe(flow, item)
                                }
                            SelectionRow(
                                item,
                                flow.source.user,
                                details[item],
                                badge(item),
                                errors[item],
                                item in selected,
                                !busy,
                            ) {
                                selected = if (it) selected + item else selected - item
                            }
                        }
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Detail("${selected.size} selected  •  ${estimate(selected)}")
                val unknown = selectionRoots(selected).filter { it !in details && it !in errors }
                TextButton({ loadDetails(unknown) }, enabled = !busy && unknown.isNotEmpty()) {
                    Text("Estimate selected sizes")
                }
            }
        }
    }

    private fun order(items: List<Choice>): List<Choice> {
        val metric: (Choice) -> Long? =
            when (sort) {
                Sort.SIZE -> { item -> details[item]?.size }
                Sort.VERSION -> { item -> details[item]?.version?.toLongOrNull() }
                else -> { _ -> null }
            }
        val byId = compareBy<Choice, String>(String.CASE_INSENSITIVE_ORDER) { it.id }
        val comparator =
            when (sort) {
                Sort.NAME ->
                    compareBy<Choice, String>(String.CASE_INSENSITIVE_ORDER) {
                            badge(it)?.name ?: it.id
                        }
                        .then(byId)
                Sort.PACKAGE -> byId
                else -> compareBy(metric).then(byId)
            }
        val known =
            if (sort == Sort.SIZE || sort == Sort.VERSION) items.filter { metric(it) != null }
            else items
        return known.sortedWith(if (descending) comparator.reversed() else comparator) +
            (if (known.size == items.size) emptyList()
            else items.filter { metric(it) == null }.sortedWith(byId))
    }
}

@Composable
internal fun CategoryHeader(
    label: String,
    capability: Capability,
    implemented: Boolean,
    open: Boolean,
    description: String,
    count: Int,
    estimate: String,
    state: ToggleableState,
    bulkEnabled: Boolean,
    toggle: () -> Unit,
    toggleAll: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f)
                    .clickable(enabled = implemented, role = Role.Button, onClick = toggle)
                    .semantics {
                        if (implemented) stateDescription = if (open) "Expanded" else "Collapsed"
                    }
                    .padding(vertical = 8.dp)
            ) {
                Text(
                    if (!implemented) label else "${if (open) "−" else "+"}  ${label}",
                    style = MaterialTheme.typography.titleSmall,
                )
                CapabilityBadge(capability)
                Detail(description)
            }
            if (implemented) {
                Column(horizontalAlignment = Alignment.End) {
                    Row(
                        Modifier.triStateToggleable(
                                state,
                                enabled = bulkEnabled,
                                role = Role.Checkbox,
                                onClick = toggleAll,
                            )
                            .semantics { contentDescription = "Select all ${label}" }
                            .padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TriStateCheckbox(state, onClick = null, enabled = bulkEnabled)
                        Text("Select all", style = MaterialTheme.typography.labelMedium)
                    }
                    Text(
                        "$count selected  •  $estimate",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionRow(
    item: Choice,
    user: Int,
    info: ItemInfo?,
    badge: AppBadge?,
    error: String?,
    checked: Boolean,
    enabled: Boolean,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (item.isApp) AppIcon(item.id, badge)
        Column(Modifier.weight(1f)) {
            val title =
                if (item.isApp) badge?.name ?: item.id
                else if (item.directory) "Folder • ${item.id}" else item.id
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (item.isApp) {
                if (title != item.id) Detail(item.id)
                if (badge?.provisional == true) Detail("Cached preview • unconfirmed")
                Detail(
                    "Version ${info?.versionName ?: "unknown"}  •  Code ${info?.version ?: "unknown"}  •  Android user $user"
                )
            }
            CapabilityBadge(
                adbCapability(if (error != null) false else if (info != null) true else null)
            )
            Text(
                error ?: (info?.let { formatSize(it.size) } ?: "Size unknown"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Column(Modifier.width(if (item.isApp) 172.dp else 90.dp)) {
            SelectionToggle(
                if (item.isApp) "APK" else "Include",
                "Select ${if (item.isApp) "APK for " else ""}${item.id}",
                checked,
                enabled && (error == null || checked),
                change,
            )
            if (item.isApp) {
                SelectionToggle("App data", "App data for ${item.id}", false, false) {}
                CapabilityBadge(Capability(Access.ROOT, Availability.UNAVAILABLE, PRIVATE_DATA))
                Text(PRIVATE_DATA, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    HorizontalDivider()
}

@Composable
internal fun SelectionToggle(
    label: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.toggleable(
                checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = change,
            )
            .semantics { contentDescription = description }
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Checkbox(checked, null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}
