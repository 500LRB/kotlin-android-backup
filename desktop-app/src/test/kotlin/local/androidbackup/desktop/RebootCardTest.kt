package local.androidbackup.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import local.androidbackup.core.*
import local.androidbackup.device.RebootMode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RebootCardTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun confirmationIsBoundToSelectedDeviceAndDisabledDuringTransfer() {
        val device = Device("fixture", 7, null, DeviceMode.AUTHORIZED, Connection.USB)
        val inventory = Inventory(listOf(device))
        val target = requireNotNull(inventory.target(device))
        val info =
            Inspection(
                target,
                mapOf("Manufacturer" to "Samsung"),
                RootState.UNKNOWN,
                null,
                emptyList(),
            )
        val screen =
            ScreenState(
                Preferences(),
                searching = false,
                selected = target,
                inventory = inventory,
                info = info,
            )
        var busy by mutableStateOf(false)
        val calls = mutableListOf<Action>()
        ui.setContent { DesktopScreen(screen, calls::add, { null }, {}, null, busy) }
        val choose = ui.onNodeWithText("Choose reboot mode")
        choose.performScrollTo().performClick()
        ui.onNodeWithText("Bootloader/Fastboot").assertIsNotEnabled()
        ui.onNodeWithText("Download mode").performClick()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertTrue(calls.isEmpty()) }

        choose.performClick()
        ui.onNodeWithText("System").performClick()
        ui.runOnIdle { busy = true }
        ui.onNodeWithText("Reboot", substring = false).assertIsNotEnabled()
        ui.onNodeWithText("Cancel").performClick()
        choose.assertIsNotEnabled()
        ui.runOnIdle { busy = false }
        choose.performClick()
        ui.onNodeWithText("System").performClick()
        ui.onNodeWithText("Reboot", substring = false).performClick()
        ui.runOnIdle { assertEquals(listOf(Action.Reboot(target, RebootMode.SYSTEM)), calls) }
    }
}
