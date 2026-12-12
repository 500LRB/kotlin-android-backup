package local.androidbackup.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.*
import org.junit.*
import org.junit.rules.TemporaryFolder

class BackupFlowTest {
    @get:Rule val ui = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun openWizard(flow: BackupWorkflow) {
        ui.setContent {
            var page by remember { mutableStateOf(Page.BACKUP) }
            BackupContent(
                flow,
                { page = Page.OVERVIEW },
                layout = { body, footer, active, _ ->
                    DesktopScreen(
                        ScreenState(Preferences(), page = page),
                        { if (it is Action.Navigate) page = it.page },
                        { null },
                        body,
                        if (page == Page.BACKUP || active) footer else null,
                    )
                },
            ) {
                tmp.root.toPath()
            }
        }
    }

    @Test
    fun inspectionCompletionRestoresTheNormalStatusBar() {
        val session = DeviceSession("fixture", 7)
        val report =
            Inspection(session, mapOf("Current user" to "0"), RootState.UNKNOWN, null, emptyList())
        var screen by
            mutableStateOf(
                ScreenState(
                    Preferences(Theme.Dark),
                    page = Page.INFO,
                    stage = Stage.INSPECT,
                    selected = session,
                )
            )
        ui.setContent { DesktopScreen(screen, {}, { null }, {}, null) }
        val steps =
            ui.onNodeWithContentDescription(
                "Validate ADB, completed. Select device, completed. Inspect device, current"
            )
        steps.assertExists()
        ui.onNodeWithText("Finish").assertDoesNotExist()
        ui.runOnIdle { screen = screen.copy(stage = null, info = report) }
        steps.assertDoesNotExist()
        ui.onNodeWithText("Device ready  •  fixture").assertIsDisplayed()
    }

    @Test
    fun reviewedPublicFolderProducesVerifiedFilesAndEmptyDirectories() {
        val dir = "/storage/emulated/10/Documents"
        val path = "$dir/report.txt"
        val bytes = "fixture report".toByteArray()
        val hash =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }
        val session = DeviceSession("fixture", 7)
        val runner = CommandRunner { cmd ->
            val args = cmd.args
            val output =
                if (args == listOf("devices", "-l"))
                    "List of devices attached\nfixture device transport_id:7"
                else {
                    Assert.assertEquals(listOf("-t", "7"), args.take(2))
                    when {
                        "get-serialno" in args -> "fixture"
                        "get-current-user" in args -> "10"
                        "packages" in args -> ""
                        "realpath" in args -> args.last().trim('\'')
                        "find" in args && "d" in args -> "$dir\u0000$dir/empty\u0000"
                        "find" in args -> "$path\u0000"
                        "test" in args -> ""
                        "stat" in args -> "${bytes.size} 123"
                        "sha256sum" in args -> "$hash  -"
                        "exec-out" in args -> {
                            Files.write(requireNotNull(cmd.transfer).file, bytes)
                            ""
                        }
                        else -> error("Unexpected command")
                    }
                }
            Reply(0, output, "")
        }
        val flow =
            BackupWorkflow(
                BackupSource(session, 10, Installation(Path.of("adb"), "1.0.41", null), runner),
                Inspection(session, emptyMap(), RootState.UNKNOWN, 0, emptyList()),
            )
        openWizard(flow)
        val categories = ui.onNodeWithTag("backup-categories")
        categories.performScrollToKey("Contacts")
        ui.onNodeWithText("Contacts").assertIsNotEnabled()
        categories.performScrollToKey("Documents")
        ui.onNodeWithText("+  Documents", substring = true).performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Folder • $dir").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Select $dir").performClick()
        ui.onNodeWithText("Choose destination directory").performClick()
        ui.onNodeWithText("Review 1 selected items").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Confirm and back up").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Confirm and back up").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText(
                if (java.io.File.separatorChar == '\\') "Completed with warnings" else "Completed and verified"
            ).fetchSemanticsNodes().isNotEmpty()
        }
        val snapshot = tmp.root.listFiles()!!.single { it.name.startsWith("backup-") }
        Assert.assertArrayEquals(bytes, snapshot.resolve("item-0-0.bin").readBytes())
        Assert.assertTrue(snapshot.resolve("manifest.json").readText().contains("$dir/empty"))
    }

    @Test
    fun selectedSplitPackageReachesVerifiedDirectoryFromTheReviewScreen() {
        // Resource-only APK built with aapt2 and a 32px PNG launcher icon.
        val bytes = javaClass.getResourceAsStream("/field-notes.apk")!!.use { it.readBytes() }
        val releaseTransfer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val executing = java.util.concurrent.atomic.AtomicBoolean(false)
        val previews = java.util.concurrent.atomic.AtomicInteger()
        val hash =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }
        val session = DeviceSession("fixture", 7)
        val runner = CommandRunner { request ->
            val args = request.args
            val response =
                if (args == listOf("devices", "-l"))
                    "List of devices attached\nfixture device transport_id:7"
                else {
                    Assert.assertEquals(listOf("-t", "7"), args.take(2))
                    when {
                        args.last() == "get-serialno" -> "fixture"
                        args.last() == "get-current-user" -> "0"
                        "packages" in args -> "package:example.fixture\npackage:ez.other"
                        "path" in args ->
                            if (args.last() == "ez.other") "package:/data/app/other.apk"
                            else "package:/data/app/base.apk\npackage:/data/app/split.apk"
                        "dumpsys" in args ->
                            if (args.last() == "ez.other")
                                "versionName=1.0\nversionCode=1\nsplits=[base]"
                            else "versionName=1.0\nversionCode=1\nsplits=[base, config.test]"
                        args.drop(2) == listOf("shell", "-T", "sh") -> {
                            val script = requireNotNull(request.input)
                            Assert.assertTrue(script.contains("/data/app/base.apk") && script.contains("/data/app/split.apk"))
                            val row = if (script.contains("sha256sum")) "$hash  -" else "${bytes.size} 123"
                            "$row\n$row"
                        }
                        "realpath" in args -> args.last().trim('\'')
                        "test" in args -> ""
                        "stat" in args ->
                            if (args.last().contains("other.apk")) "18000000 123"
                            else "${bytes.size} 123"
                        "sha256sum" in args -> "$hash  -"
                        "exec-out" in args -> {
                            if (!executing.get()) previews.incrementAndGet()
                            val transfer = requireNotNull(request.transfer)
                            Files.write(transfer.file, bytes)
                            transfer.progress(bytes.size.toLong())
                            if (executing.get()) releaseTransfer.await()
                            ""
                        }
                        else -> error("Unexpected command $args")
                    }
                }
            Reply(0, response, "")
        }
        val flow =
            BackupWorkflow(
                BackupSource(session, 0, Installation(Path.of("adb"), "1.0.41", null), runner),
                Inspection(session, emptyMap(), RootState.UNKNOWN, 1, emptyList()),
            )
        openWizard(flow)
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Version 1.0", substring = true).fetchSemanticsNodes().size == 2
        }
        Assert.assertEquals(0, previews.get())
        ui.onNodeWithContentDescription("Select APK for example.fixture").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithContentDescription("Field Notes app icon")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val search = ui.onNodeWithText("Search apps or files")
        search.performTextInput("Field Notes")
        ui.onNodeWithContentDescription("Field Notes app icon").assertIsDisplayed()
        ui.onNodeWithText("ez.other").assertDoesNotExist()
        search.performTextClearance()
        ui.onNodeWithContentDescription("App data for example.fixture").assertIsNotEnabled()
        val selectAll = ui.onNodeWithContentDescription("Select all User apps")
        selectAll.assert(
            SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.ToggleableState,
                androidx.compose.ui.state.ToggleableState.Indeterminate,
            )
        )
        ui.onNodeWithText("−  User apps", substring = true).performClick()
        ui.onNodeWithContentDescription("Select APK for example.fixture").assertDoesNotExist()
        ui.onNodeWithText("+  User apps", substring = true).performClick()
        ui.onNodeWithContentDescription("Select APK for example.fixture").assertIsOn()
        selectAll.performClick().assertIsOn()
        selectAll.performClick().assertIsOff()
        ui.onNodeWithContentDescription("Select APK for example.fixture").performClick()
        ui.onNodeWithText("Choose destination directory").performClick()
        ui.onNodeWithText("Review 1 selected items").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Confirm and back up").fetchSemanticsNodes().isNotEmpty()
        }
        Assert.assertTrue(tmp.root.listFiles()!!.isEmpty())
        ui.waitUntil(10000) {
            ui.onAllNodesWithContentDescription("Field Notes app icon")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Field Notes").assertExists()
        ui.onNodeWithText("base.apk", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Show 2 APK components").performClick()
        ui.onNodeWithText("base.apk", substring = true).assertExists()
        ui.onNodeWithText("Overview").performClick()
        ui.onAllNodesWithText("Restore").assertCountEquals(2)
        ui.onAllNodesWithText("Restore")[0].assertIsEnabled()
        ui.onAllNodesWithText("Restore")[1].assertIsEnabled()
        ui.onNode(
                hasText("New backup") and
                    hasClickAction() and
                    SemanticsMatcher.expectValue(
                        androidx.compose.ui.semantics.SemanticsProperties.Role,
                        androidx.compose.ui.semantics.Role.Button,
                    )
            )
            .performClick()
        executing.set(true)
        ui.onNodeWithText("Confirm and back up").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Transferring", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        ui.onNodeWithText("Operation queue").assertExists()
        ui.onNodeWithContentDescription("Field Notes app icon").assertExists()
        ui.onNodeWithText("Follow active item").performClick()
        ui.onNodeWithText("Show 2 APK components").performClick()
        ui.onNodeWithText("split.apk", substring = true).assertExists()
        ui.onNodeWithText("Overview").performClick()
        ui.onNodeWithText("Cancel operation").assertExists()
        releaseTransfer.complete(Unit)
        ui.onNode(
                hasText("New backup") and
                    hasClickAction() and
                    SemanticsMatcher.expectValue(
                        androidx.compose.ui.semantics.SemanticsProperties.Role,
                        androidx.compose.ui.semantics.Role.Button,
                    )
            )
            .performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Completed with warnings").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Verified", substring = false).assertExists()
        ui.onNodeWithText("Show diagnostic log").performClick()
        ui.onAllNodesWithText("Signing certificate unverified", substring = true)[0].assertExists()
        val snapshot = tmp.root.listFiles()!!.single { it.name.startsWith("backup-") }
        Assert.assertEquals(1, previews.get())
        Assert.assertEquals(2, snapshot.listFiles()!!.count { it.extension == "apk" })
        Assert.assertTrue(snapshot.resolve("manifest.json").isFile)
    }
}
