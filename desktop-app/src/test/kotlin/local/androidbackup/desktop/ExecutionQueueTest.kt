package local.androidbackup.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus.*
import org.junit.Rule
import org.junit.Test

class ExecutionQueueTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun followingCanBeDisabledAndResultsRemainAfterCancellation() {
        val queue =
            ExecutionQueue((1..30).map { QueueItem("File $it", QueueKind.FILE, 5) }, "Restore")
        ui.setContent {
            DesktopScreen(
                ScreenState(Preferences(), page = Page.RESTORE),
                {},
                { null },
                { ExecutionQueueView(queue, Modifier.fillMaxSize()) },
                null,
            )
        }
        ui.onNodeWithText("Follow active item").performClick()
        queue.accept(ExecutionEvent("File 30", TRANSFERRING, "Transferring", bytes = 2, total = 5))
        ui.waitForIdle()
        ui.onNodeWithText("File 1").assertIsDisplayed()
        ui.onNodeWithText("Follow active item").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("File 30").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("File 30").assertIsDisplayed()
        ui.onNodeWithText("2 B / 5 B").assertExists()
        queue.accept(ExecutionEvent("File 30", VERIFIED, "Target verified"))
        queue.finish(CANCELLED, "Restore cancelled")
        ui.onNodeWithText("Verified", substring = false).assertExists()
        ui.onAllNodesWithText("Cancelled", substring = false)[0].assertExists()
        ui.onNodeWithText("Show diagnostic log").performClick()
        ui.onNodeWithText("Restore cancelled", substring = true).assertExists()
        ui.onNodeWithText("Target verified • File 30", substring = true).assertExists()
    }
}
