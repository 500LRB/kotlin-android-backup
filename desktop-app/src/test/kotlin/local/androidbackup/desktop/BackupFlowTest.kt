package local.androidbackup.desktop

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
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
                layout = { body, footer, active ->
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
        ui.waitUntil(10000) {
            ui.onNodeWithText("User apps")
                .fetchSemanticsNode()
                .config
                .contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
                .not()
        }
        ui.onNodeWithText("User apps").performClick()
        ui.onNodeWithText("Documents").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Folder • $dir").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Folder • $dir").performClick()
        ui.onNodeWithText("Choose destination directory").performClick()
        ui.onNodeWithText("Review 1 selected items").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Confirm and back up").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Confirm and back up").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Completed and verified").fetchSemanticsNodes().isNotEmpty()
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
                        "packages" in args -> "package:example.fixture"
                        "path" in args -> "package:/data/app/base.apk\npackage:/data/app/split.apk"
                        "dumpsys" in args ->
                            "versionName=1.0\nversionCode=1\nsplits=[base, config.test]"
                        "realpath" in args -> args.last().trim('\'')
                        "test" in args -> ""
                        "stat" in args -> "${bytes.size} 123"
                        "sha256sum" in args -> "$hash  -"
                        "exec-out" in args -> {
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
            ui.onAllNodesWithText("example.fixture").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("example.fixture").performClick()
        ui.onNodeWithText("Choose destination directory").performClick()
        ui.onNodeWithText("Review 1 selected items").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("Confirm and back up").fetchSemanticsNodes().isNotEmpty()
        }
        Assert.assertTrue(tmp.root.listFiles()!!.isEmpty())
        ui.onNodeWithText("Field Notes").assertExists()
        ui.onNodeWithContentDescription("Field Notes app icon").assertExists()
        ui.onNodeWithText("base.apk", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Show 2 APK components").performClick()
        ui.onNodeWithText("base.apk", substring = true).assertExists()
        ui.onNodeWithText("Overview").performClick()
        ui.onNodeWithText("Restore").assertIsNotEnabled()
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
        val snapshot = tmp.root.listFiles()!!.single { it.name.startsWith("backup-") }
        Assert.assertEquals(2, snapshot.listFiles()!!.count { it.extension == "apk" })
        Assert.assertTrue(snapshot.resolve("manifest.json").isFile)
    }
}
