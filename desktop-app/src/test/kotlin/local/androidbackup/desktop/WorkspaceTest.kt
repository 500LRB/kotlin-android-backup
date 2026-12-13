package local.androidbackup.desktop

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import local.androidbackup.adb.*
import local.androidbackup.core.*
import local.androidbackup.device.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class WorkspaceTest {
    @get:Rule val files = TemporaryFolder()
    private val first = Device("A", 3, null, DeviceMode.AUTHORIZED, Connection.USB)
    private val second = Device("B", 7, null, DeviceMode.AUTHORIZED, Connection.NETWORK)
    private class Bridge(var inventory: Inventory) : DeviceBridge {
        val started = CompletableDeferred<DeviceSession>()
        val stopped = CompletableDeferred<Unit>()
        var suspendInspection = true
        var profileKey: String? = null
        override suspend fun devices() = inventory
        override suspend fun inspect(target: DeviceSession, checkExistingRoot: Boolean, experimentalLegacy: Boolean, progress: (ProbeProgress) -> Unit): Inspection {
            progress(ProbeProgress("Testing", 0, 1))
            started.complete(target)
            if (suspendInspection) try { awaitCancellation() } finally { stopped.complete(Unit) }
            return Inspection(target, mapOf("Current user" to "0", "API level" to "23"), RootState.UNKNOWN, null, emptyList(), profileKey)
        }
        override suspend fun connect(endpoint: String) = error("unexpected connection")
        override suspend fun pair(endpoint: String, code: String) = error("unexpected pairing")
        override suspend fun discoverWireless() = emptyList<String>()
    }

    private fun scenario(profiles: DeviceProfiles? = null, test: suspend (Workspace, Bridge) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val bridge = Bridge(Inventory(listOf(first, second)))
        try {
            val model = Workspace(scope, Preferences(), null, { Installation(Path.of("adb"), "1.0.41", null) },
                { bridge }, {}, 60_000, profiles)
            withTimeout(5000) {
                model.state.first { it.inventory != null }
                test(model, bridge)
            }
        } finally { scope.cancel() }
    }

    @Test fun reconnectNeverRetargetsAndCancelsInFlightInspection() = scenario { model, bridge ->
        model.dispatch(Action.Start())
        assertEquals(Page.DEVICES, model.state.value.page)
        model.dispatch(Action.Choose(second))
        model.dispatch(Action.RootConsent(true))
        model.dispatch(Action.Next)
        assertEquals(DeviceSession("B", 7), bridge.started.await())
        model.dispatch(Action.Navigate(Page.OVERVIEW))
        assertNotNull(model.state.value.progress)
        assertFalse(model.state.value.consent)
        bridge.inventory = Inventory(listOf(first, second.copy(transportId = 21)))
        model.dispatch(Action.Refresh)
        model.state.first { it.selected == null && it.notice != null }
        bridge.stopped.await()
        assertNull(model.state.value.info)
        assertEquals(Stage.DEVICE, model.state.value.stage)
        assertEquals(Page.OVERVIEW, model.state.value.page)
    }

    @Test fun wizardKeepsSelectionOnBackAndInvalidatesInspectionWhenTargetChanges() = scenario { model, bridge ->
        bridge.suspendInspection = false
        model.dispatch(Action.Choose(first))
        model.dispatch(Action.Back)
        assertEquals(first.serial, model.state.value.selected?.serial)
        model.dispatch(Action.Next)
        model.dispatch(Action.Next)
        model.state.first { it.info != null }
        model.dispatch(Action.Back)
        model.dispatch(Action.Choose(second))
        assertNull(model.state.value.info)
        model.dispatch(Action.Cancel)
        assertNull(model.state.value.selected)
        assertNull(model.state.value.stage)
    }

    @Test fun successfulInspectionReturnsToEitherWorkflowAutomatically() = scenario { model, bridge ->
        bridge.suspendInspection = false
        for (page in listOf(Page.BACKUP, Page.RESTORE)) {
            model.dispatch(Action.Start(returnTo = page))
            assertEquals(Page.DEVICES, model.state.value.page)
            model.dispatch(Action.Choose(first))
            model.dispatch(Action.Next)
            val ready = model.state.first { it.stage == null && it.info != null }
            assertEquals(page, ready.page)
            assertTrue(ready.notice.orEmpty().startsWith("Device ready"))
        }
    }

    @Test fun anInvalidCustomExecutableClearsPreviousState() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val bridge = Bridge(Inventory(listOf(first)))
        try {
            val model = Workspace(scope, Preferences(), null, {
                if (it.isNotEmpty()) throw AdbFailure("Invalid path")
                Installation(Path.of("adb"), "1.0.41", null)
            }, { bridge }, {})
            withTimeout(5000) {
                model.state.first { it.inventory != null }
                model.dispatch(Action.Choose(first))
                model.dispatch(Action.Configure("missing"))
                val s = model.state.first { it.discoveryError != null }
                assertNull(s.selected)
                assertNull(s.installation)
                assertNull(s.inventory)
                model.dispatch(Action.Start())
                assertEquals(Page.SETTINGS, model.state.value.page)
                assertEquals(Stage.TOOLS, model.state.value.stage)
            }
        } finally { scope.cancel() }
    }

    @Test fun profilesSurviveDisconnectAndRestartWithoutRestoringAuthorization() {
        val directory = files.root.toPath().resolve("profiles")
        val key = "e".repeat(64)
        scenario(DeviceProfiles(directory)) { model, bridge ->
            bridge.suspendInspection = false
            bridge.profileKey = key
            model.dispatch(Action.Choose(first))
            model.dispatch(Action.Next)
            model.state.first { it.info != null }
            bridge.inventory = Inventory(emptyList())
            model.dispatch(Action.Refresh)
            val offline = model.state.first { it.selected == null }
            assertNull(offline.info)
            assertEquals(key, offline.savedDevices.single().key)
        }
        scenario(DeviceProfiles(directory)) { model, _ ->
            val saved = model.state.first { it.savedDevices.isNotEmpty() }
            assertNull(saved.selected)
            assertNull(saved.info)
            model.dispatch(Action.ForgetDevice(key))
            model.state.first { it.savedDevices.isEmpty() }
            assertTrue(DeviceProfiles(directory).list().isEmpty())
        }
    }

    @Test fun savingConnectionEndpointsIsExplicitAndValidated() = scenario { model, _ ->
        model.dispatch(Action.SaveEndpoint("invalid"))
        assertTrue(model.state.value.prefs.endpoints.isEmpty())
        repeat(2) { model.dispatch(Action.SaveEndpoint("192.0.2.1:5555")) }
        assertEquals(listOf("192.0.2.1:5555"), model.state.value.prefs.endpoints)
        model.dispatch(Action.ForgetEndpoint("192.0.2.1:5555"))
        assertTrue(model.state.value.prefs.endpoints.isEmpty())
    }

    @Test fun preferencesRoundTripAcrossInstancesAndReplacePreviousValues() {
        val path = files.root.toPath().resolve("app/settings.properties")
        val file = PreferenceFile(path)
        assertEquals(Preferences(), file.load())
        val prefs = Preferences(Theme.Dark, "custom path/设备/adb", false, experimentalLegacy = true,
            allowLargeBackups = true, fastBackup = true, endpoints = listOf("192.0.2.12:5555"), exclusions = listOf("*.tmp", "Thumb?"))
        file.save(prefs)
        assertEquals(prefs, PreferenceFile(path).load())
        file.save(Preferences())
        assertEquals(Preferences(), PreferenceFile(path).load())
    }
}
