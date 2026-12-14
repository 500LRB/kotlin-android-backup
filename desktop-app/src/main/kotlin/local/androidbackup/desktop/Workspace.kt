package local.androidbackup.desktop

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import local.androidbackup.adb.*
import local.androidbackup.core.*
import local.androidbackup.device.*
import java.io.IOException

enum class Page(val title: String) {
    OVERVIEW("Overview"), BACKUP("New backup"), DEVICES("Connected devices"), WIRELESS("Wireless debugging"), INFO("Device information"),
    RESTORE("Restore"), SETTINGS("Settings"), ABOUT("About")
}
enum class Stage(val title: String, val page: Page) {
    TOOLS("Validate ADB", Page.SETTINGS), DEVICE("Select device", Page.DEVICES), INSPECT("Inspect device", Page.INFO)
}

data class ScreenState(
    val prefs: Preferences, val page: Page = Page.OVERVIEW, val stage: Stage? = null,
    val installation: Installation? = null, val searching: Boolean = true, val readingDevices: Boolean = false,
    val inventory: Inventory? = null, val discoveryError: String? = null, val listError: String? = null,
    val selected: DeviceSession? = null, val info: Inspection? = null, val progress: ProbeProgress? = null,
    val consent: Boolean = false, val nonRoot: Boolean = prefs.attemptWithoutRoot, val notice: String? = null,
    val rebooting: Boolean = false,
    val toolsProgress: ToolsProgress? = null,
    val savedDevices: List<SavedDevice> = emptyList(),
    val wirelessBusy: Boolean = false, val wirelessMessage: String? = null, val services: List<String> = emptyList()
)

internal fun Inspection.canUseDirectoryWorkflows(experimental: Boolean = false): Boolean =
    fields["Current user"]?.toIntOrNull()?.let { it >= 0 } == true &&
        fields["API level"]?.toIntOrNull()?.let { it >= 23 || (experimental && it in 8..22) } != false

internal fun ScreenState.canReboot(target: DeviceSession, mode: RebootMode): Boolean =
    !rebooting && !wirelessBusy && !searching && stage == null && progress == null && selected == target &&
        inventory?.contains(target) == true && info?.let { it.target == target && mode.unavailableReason(it) == null } == true

sealed interface Action {
    data object InstallTools : Action
    data object CancelInstall : Action
    data class EnableTcp(val target: DeviceSession) : Action
    data class SaveEndpoint(val value: String) : Action
    data class ForgetEndpoint(val value: String) : Action
    data object ClearPreviews : Action
    data class ForgetDevice(val key: String) : Action
    data class Reboot(val target: DeviceSession, val mode: RebootMode) : Action
    data class Navigate(val page: Page) : Action
    data class Configure(val path: String) : Action
    data class Choose(val device: Device) : Action
    data class SetTheme(val theme: Theme) : Action
    data class DefaultFallback(val enabled: Boolean) : Action
    data class FeatureFallback(val enabled: Boolean) : Action
    data class RootConsent(val enabled: Boolean) : Action
    class Pair(val endpoint: String, val code: String) : Action
    data class Connect(val endpoint: String) : Action
    data object Mdns : Action
    data class Start(val returnTo: Page? = null) : Action
    data class ExperimentalLegacy(val enabled: Boolean) : Action
    data class AllowLargeBackups(val enabled: Boolean) : Action
    data class Exclude(val patterns: List<String>) : Action
    data class FastBackup(val enabled: Boolean) : Action
    data object Refresh : Action
    data object Back : Action
    data object Next : Action
    data object Cancel : Action
}

// Actions, the polling loop and probe callbacks run on the supplied UI dispatcher.
// Blocking process and preference I/O are confined to IO by their adapters.
class Workspace(
    private val scope: CoroutineScope, prefs: Preferences, initialNotice: String?,
    private val locate: suspend (String) -> Installation, private val bridgeFor: (Installation) -> DeviceBridge,
    private val save: suspend (Preferences) -> Unit, private val pollMs: Long = 4_000,
    private val profiles: DeviceProfiles? = null,
    private val tools: ManagedTools? = null,
) {
    private val mutable = MutableStateFlow(ScreenState(prefs, notice = initialNotice))
    val state = mutable.asStateFlow()
    private val s get() = mutable.value
    private var bridge: DeviceBridge? = null
    private var download: Job? = null
    private var monitor: Job? = null
    private var inspection: Job? = null
    private var setupDestination: Page? = null
    private var wireless: Job? = null
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    private val saves = Channel<Preferences>(Channel.CONFLATED)

    private val profileLock = Mutex()

    init {
        scope.launch {
            for (value in saves) try { save(value) } catch (_: IOException) {
                mutable.value = s.copy(notice = "Could not save preferences. Check the configuration directory permissions.")
            }
        }
        configure(prefs.adbPath)
        if (profiles != null) scope.launch { updateProfiles {} }
    }

    private suspend fun updateProfiles(change: DeviceProfiles.() -> Unit) {
        val store = profiles ?: return
        profileLock.withLock {
            try {
                val saved = withContext(Dispatchers.IO) {
                    store.change()
                    store.list()
                }
                mutable.value = s.copy(savedDevices = saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.value = s.copy(notice = "Could not access saved device profiles.")
            }
        }
    }

    fun dispatch(action: Action, transferBusy: Boolean = false) {
        if (transferBusy && (action is Action.Configure || action is Action.Pair || action is Action.Connect || action == Action.Mdns)) return
        if (s.rebooting && action !is Action.Navigate && action != Action.Refresh) return
        if (s.toolsProgress != null && action != Action.CancelInstall && action !is Action.Navigate) return
        when (action) {
            Action.CancelInstall -> download?.cancel()
            Action.InstallTools -> if (!transferBusy && !s.searching && !s.wirelessBusy && s.progress == null) install()
            is Action.EnableTcp -> if (!transferBusy && s.stage == null && s.progress == null &&
                s.selected == action.target && s.info?.target == action.target &&
                s.inventory?.devices?.any { it.connection == Connection.USB && s.inventory?.target(it) == action.target } == true
            ) wireless {
                try { enableTcp(action.target) } finally { invalidate() }
                "ADB restart requested on port 5555. Connect manually and inspect the new transport."
            }
            is Action.SaveEndpoint -> try {
                val endpoint = validateEndpoint(action.value)
                preferences(s.prefs.copy(endpoints = (listOf(endpoint) + s.prefs.endpoints).distinct().take(16)))
            } catch (error: AdbFailure) {
                mutable.value = s.copy(wirelessMessage = error.message)
            }
            is Action.ForgetEndpoint -> preferences(s.prefs.copy(endpoints = s.prefs.endpoints - action.value))
            Action.ClearPreviews -> if (!transferBusy) scope.launch { updateProfiles { clearPreviews() } }
            is Action.ForgetDevice -> if (!transferBusy && s.savedDevices.any { it.key == action.key }) {
                scope.launch { updateProfiles { remove(action.key) } }
            }
            is Action.Reboot -> if (!transferBusy && s.canReboot(action.target, action.mode)) reboot(action)
            is Action.Navigate -> mutable.value = s.copy(page = action.page)
            is Action.Configure -> {
                preferences(s.prefs.copy(adbPath = action.path.trim()))
                configure(s.prefs.adbPath)
            }
            is Action.Choose -> {
                val target = s.inventory?.target(action.device) ?: return
                if (s.selected != target) {
                    inspection?.cancel()
                    mutable.value = s.copy(selected = target, progress = null, info = null, consent = false,
                        nonRoot = s.prefs.attemptWithoutRoot, stage = Stage.DEVICE, notice = null)
                } else go(Stage.DEVICE)
            }
            is Action.SetTheme -> preferences(s.prefs.copy(theme = action.theme))
            is Action.DefaultFallback -> {
                preferences(s.prefs.copy(attemptWithoutRoot = action.enabled))
                if (s.selected == null) mutable.value = s.copy(nonRoot = action.enabled)
            }
            is Action.FeatureFallback -> mutable.value = s.copy(nonRoot = action.enabled)
            is Action.RootConsent -> mutable.value = s.copy(consent = action.enabled)
            is Action.Pair -> wireless { pair(action.endpoint, action.code); "Pairing approved. Enter the separate connection port." }
            is Action.Connect -> wireless { connect(action.endpoint); "Connected. Select the device in Connected devices." }
            Action.Mdns -> wireless {
                val found = discoverWireless()
                mutable.value = s.copy(services = found)
                if (found.isEmpty()) "No wireless debugging services advertised." else "${found.size} advertised service(s)."
            }
            Action.Refresh -> if (bridge == null) configure(s.prefs.adbPath) else refresh.trySend(Unit)
            is Action.Start -> {
                setupDestination = action.returnTo
                inspection?.cancel()
                mutable.value = s.copy(progress = null, notice = null)
                go(if (s.installation != null || s.searching) Stage.DEVICE else Stage.TOOLS)
            }
            is Action.ExperimentalLegacy -> {
                if (transferBusy || s.prefs.experimentalLegacy == action.enabled) return
                preferences(s.prefs.copy(experimentalLegacy = action.enabled))
                inspection?.cancel()
                mutable.value = s.copy(info = null, progress = null,
                    stage = if (s.stage == Stage.INSPECT) Stage.DEVICE else s.stage,
                    notice = if (s.selected != null) "Inspect the device again to apply compatibility settings." else s.notice)
            }
            is Action.AllowLargeBackups -> if (!transferBusy) preferences(s.prefs.copy(allowLargeBackups = action.enabled))
            is Action.Exclude -> if (!transferBusy) {
                try {
                    val rules = local.androidbackup.backup.Exclusions(action.patterns)
                    preferences(s.prefs.copy(exclusions = rules.patterns))
                    mutable.value = s.copy(notice = "Exclusions saved. Review a new selection.")
                } catch (error: IllegalArgumentException) {
                    mutable.value = s.copy(notice = error.message)
                }
            }
            is Action.FastBackup -> if (!transferBusy) preferences(s.prefs.copy(fastBackup = action.enabled))
            Action.Next -> when (s.stage) {
                Stage.TOOLS -> if (s.installation != null) go(Stage.DEVICE)
                Stage.DEVICE -> if (s.selected?.let { s.inventory?.contains(it) } == true) { go(Stage.INSPECT); inspect() }
                Stage.INSPECT -> Unit
                null -> Unit
            }
            Action.Back -> when (s.stage) {
                Stage.INSPECT -> { inspection?.cancel(); mutable.value = s.copy(progress = null); go(Stage.DEVICE) }
                Stage.DEVICE -> if (s.installation == null) go(Stage.TOOLS)
                else -> Unit
            }
            Action.Cancel -> {
                setupDestination = null
                inspection?.cancel()
                mutable.value = s.copy(stage = null, page = Page.OVERVIEW, selected = null, info = null,
                    progress = null, consent = false, notice = "Device setup cancelled.")
            }
        }
    }

    private fun go(stage: Stage) { mutable.value = s.copy(stage = stage, page = stage.page) }
    private fun preferences(value: Preferences) {
        mutable.value = s.copy(prefs = value)
        saves.trySend(value)
    }

    private fun install() {
        val installer = tools ?: return
        mutable.value = s.copy(toolsProgress = ToolsProgress("Connecting", 0, 0), notice = null)
        download = scope.launch {
            try {
                val path = installer.install { progress ->
                    mutable.update { it.copy(toolsProgress = progress) }
                }.toString()
                preferences(s.prefs.copy(adbPath = path))
                configure(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutable.value = s.copy(notice = "Platform Tools installation failed. ${error.message ?: "Select ADB manually."}")
            } finally {
                mutable.value = s.copy(toolsProgress = null)
            }
        }
    }

    private fun configure(path: String) {
        monitor?.cancel()
        inspection?.cancel()
        wireless?.cancel()
        bridge = null
        val stage = s.stage?.let { Stage.TOOLS }
        mutable.value = ScreenState(s.prefs, page = stage?.page ?: s.page, stage = stage, notice = s.notice, savedDevices = s.savedDevices)
        monitor = scope.launch {
            val installation = try { locate(path) } catch (failure: AdbFailure) {
                mutable.value = if (s.stage == Stage.DEVICE)
                    s.copy(searching = false, discoveryError = failure.message, stage = Stage.TOOLS,
                        page = if (s.page == Page.DEVICES) Page.SETTINGS else s.page)
                else s.copy(searching = false, discoveryError = failure.message)
                return@launch
            }
            val client = bridgeFor(installation)
            bridge = client
            mutable.value = s.copy(installation = installation, searching = false)
            while (isActive) {
                mutable.value = s.copy(readingDevices = true)
                try {
                    val inventory = client.devices()
                    if (s.selected?.let { !inventory.contains(it) } == true) invalidate()
                    mutable.value = s.copy(inventory = inventory, listError = null, readingDevices = false)
                } catch (failure: AdbFailure) {
                    if (s.selected != null) invalidate()
                    mutable.value = s.copy(inventory = null, listError = failure.message, readingDevices = false)
                }
                withTimeoutOrNull(pollMs) { refresh.receive() }
            }
        }
    }

    private fun invalidate() {
        inspection?.cancel()
        val stage = if (s.stage != null) Stage.DEVICE else null
        mutable.value = s.copy(selected = null, info = null, progress = null, consent = false,
            stage = stage, page = if (s.page == Page.INFO) Page.DEVICES else s.page,
            notice = "Selected device disconnected or changed. Select an authorized connection to continue.")
    }

    private fun inspect() {
        val client = bridge ?: return
        val target = s.selected ?: return
        inspection?.cancel()
        val consent = s.consent
        mutable.value = s.copy(info = null, notice = null, consent = false)
        inspection = scope.launch {
            try {
                val info = client.inspect(target, consent, s.prefs.experimentalLegacy) { mutable.value = s.copy(progress = it) }
                if (info.profileKey != null) updateProfiles { remember(info) }
                val backupReady = info.canUseDirectoryWorkflows(s.prefs.experimentalLegacy)
                val next = setupDestination?.takeIf { backupReady }
                setupDestination = null
                mutable.value = s.copy(info = info, progress = null, stage = null,
                    page = next ?: s.page, notice = when {
                        backupReady -> "Device ready • ${target.serial}"
                        else -> "Device inspected • Directory backup and restore are unavailable on this connection."
                    })
            } catch (_: SessionLost) {
                invalidate()
                refresh.trySend(Unit)
            } catch (failure: AdbFailure) {
                mutable.value = s.copy(progress = null, notice = failure.message)
            }
        }
    }

    private fun reboot(action: Action.Reboot) {
        val client = bridge ?: return
        mutable.value = s.copy(rebooting = true, notice = null)
        scope.launch {
            try {
                client.reboot(action.target, action.mode)
                mutable.value = s.copy(selected = null, info = null, consent = false,
                    notice = "Reboot to ${action.mode.label} requested. Select the device again after it returns.")
            } catch (_: SessionLost) {
                invalidate()
            } catch (failure: AdbFailure) {
                mutable.value = s.copy(notice = failure.message ?: "Reboot request failed.")
            } finally {
                mutable.value = s.copy(rebooting = false)
                refresh.trySend(Unit)
            }
        }
    }

    private fun wireless(task: suspend DeviceBridge.() -> String) {
        val client = bridge ?: return
        if (s.wirelessBusy) return
        mutable.value = s.copy(wirelessBusy = true, wirelessMessage = null, services = emptyList())
        wireless = scope.launch {
            val message = try { client.task() } catch (failure: AdbFailure) { failure.message ?: "ADB failed." }
            mutable.value = s.copy(wirelessBusy = false, wirelessMessage = message)
            refresh.trySend(Unit)
        }
    }
}
