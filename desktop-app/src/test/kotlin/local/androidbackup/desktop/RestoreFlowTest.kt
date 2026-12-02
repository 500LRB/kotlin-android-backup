package local.androidbackup.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.*
import local.androidbackup.restore.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RestoreFlowTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun restoreSelectorShowsAppMetadataAndKeepsBulkSelectionAcrossFilters() {
        val localApk = temp.root.toPath().resolve("fixture.apk")
        javaClass.getResourceAsStream("/field-notes.apk")!!.use { Files.copy(it, localApk) }
        val app =
            RestoreItem(
                "example.notes",
                Kind.APK,
                listOf(
                    Payload(
                        localApk,
                        Part("/data/app/base.apk", Files.size(localApk), ""),
                        listOf("fixture"),
                    )
                ),
                version = 12,
                category = "User apps",
                versionName = "1.2",
            )
        val other = RestoreItem("example.other", Kind.APK, category = "User apps")
        val folder = RestoreItem("Documents/empty", Kind.DIRECTORY, category = "Documents")
        val snapshot = Snapshot(UUID.randomUUID(), 0, listOf(app, other, folder))
        val selection = RestoreSelection()
        ui.setContent {
            DesktopScreen(
                ScreenState(Preferences(), page = Page.RESTORE),
                {},
                { null },
                { selection.Content(snapshot, emptyMap(), true, Modifier.fillMaxSize()) },
                null,
            )
        }
        ui.waitUntil(10000) {
            ui.onAllNodesWithContentDescription("Field Notes app icon")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Version 1.2  •  Code 12").assertExists()
        ui.onNodeWithContentDescription("Select example.notes").performClick()
        val bulk = ui.onNodeWithContentDescription("Select all User apps")
        bulk.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ToggleableState,
                ToggleableState.Indeterminate,
            )
        )
        ui.onNodeWithText("−  User apps").performClick()
        ui.onNodeWithText("+  User apps").performClick()
        ui.onNodeWithContentDescription("Select example.notes").assertIsOn()
        val search = ui.onNodeWithText("Search apps or files")
        search.performTextInput("Field Notes")
        ui.onNodeWithContentDescription("Select example.other").assertDoesNotExist()
        bulk.performClick()
        ui.runOnIdle { assertEquals(setOf(app.id, other.id), selection.selected) }
        search.performTextClearance()
        ui.onNodeWithText("Sort by Name").performClick()
        ui.onNodeWithText("Version", substring = false).performClick()
        ui.onNodeWithText("Sort by Version").assertExists()
    }

    @Test
    fun overviewToVerifiedDirectoryRequiresConfirmation() {
        val id = "/storage/emulated/0/Documents/empty"
        val capture = Capture(Choice(id, "Documents", true), emptyList(), directories = listOf(id))
        val snapshot = runBlocking {
            DirectoryBackup()
                .write(
                    temp.root.toPath(),
                    BackupPlan("source", 0, emptyMap(), listOf(capture)),
                    { _, _, _ -> error("Unexpected transfer") },
                    { capture },
                    {},
                )
                .directory
        }
        val created = AtomicBoolean(false)
        val session = DeviceSession("target", 12)
        val info = Inspection(session, emptyMap(), RootState.UNKNOWN, null, emptyList())
        val engine =
            RestoreEngine(
                info,
                0,
                Installation(Path.of("adb"), "1.0.41", null),
                CommandRunner { request ->
                    val a = request.args
                    val response =
                        when {
                            a == listOf("devices", "-l") ->
                                "List of devices attached\ntarget device transport_id:12"
                            a.take(2) != listOf("-t", "12") -> error("Unexpected target")
                            a.last() == "get-serialno" -> "target"
                            a.last() == "get-current-user" -> "0"
                            "realpath" in a -> a.last().removeSurrounding("'")
                            "mkdir" in a -> {
                                assertEquals("'$id'", a.last())
                                created.set(true)
                                ""
                            }
                            a.last().startsWith("if [ -L ") ->
                                if (a.last().contains("'$id'") && !created.get()) "absent"
                                else "dir"
                            else -> error("Unexpected read or write")
                        }
                    Reply(0, response, "")
                },
            )
        ui.setContent {
            var page by remember { mutableStateOf(Page.OVERVIEW) }
            val wizard = remember { RestoreWizard() }
            val scope = rememberCoroutineScope()
            DesktopScreen(
                ScreenState(Preferences(), page = page, selected = session, info = info),
                { if (it is Action.Navigate) page = it.page },
                { null },
                { wizard.Body(engine, scope, { snapshot }, true) },
                if (page == Page.RESTORE)
                    ({ wizard.Bar(engine, scope, true) { page = Page.OVERVIEW } })
                else null,
            )
        }
        ui.onNode(
                hasText("Restore") and
                    SemanticsMatcher.expectValue(
                        androidx.compose.ui.semantics.SemanticsProperties.Role,
                        androidx.compose.ui.semantics.Role.Button,
                    )
            )
            .performClick()
        ui.onNodeWithText("Open backup directory").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Select all").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Select all").performClick()
        ui.onNodeWithText("Check compatibility").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Confirm restore").fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(created.get())
        ui.onNodeWithText("Confirm restore").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Restore complete").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Documents/empty").assertExists()
        ui.onNodeWithText("Verified", substring = false).assertExists()
        ui.onNodeWithText("Show diagnostic log").performClick()
        ui.onNodeWithText("Verifying directory", substring = true).assertExists()
        assertTrue(created.get())
    }
}
