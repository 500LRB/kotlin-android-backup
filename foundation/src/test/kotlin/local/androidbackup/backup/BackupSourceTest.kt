package local.androidbackup.backup

import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.core.DeviceSession
import org.junit.Assert.*
import org.junit.Test

class BackupSourceTest {
    private val file = "/storage/emulated/10/Documents/O'Brien \$test.txt"

    private fun source(replies: (List<String>) -> Reply): BackupSource {
        val runner = CommandRunner { req ->
            if (req.args == listOf("devices", "-l"))
                Reply(0, "List of devices attached\nphone device transport_id:7", "")
            else {
                assertEquals(listOf("-t", "7"), req.args.take(2))
                when (req.args.drop(2)) {
                    listOf("get-serialno") -> Reply(0, "phone", "")
                    else -> replies(req.args.drop(2))
                }
            }
        }
        return BackupSource(
            DeviceSession("phone", 7),
            10,
            Installation(Path.of("adb"), "1.0.41", null),
            runner,
        )
    }

    @Test
    fun selectedSharedFileIsQuotedAndHiddenPathsAreExcluded() = runBlocking {
        val q = "'/storage/emulated/10/Documents/O'\\''Brien \$test.txt'"
        val provider = source { args ->
            val out =
                when (args) {
                    listOf("shell", "am", "get-current-user") -> "10"
                    listOf("shell", "realpath", "'/storage/emulated/10/Documents'") ->
                        "/storage/emulated/10/Documents"
                    listOf(
                        "shell",
                        "find",
                        "'/storage/emulated/10/Documents'",
                        "-type",
                        "d",
                        "-print0",
                    ) -> "/storage/emulated/10/Documents\u0000"
                    listOf(
                        "shell",
                        "find",
                        "'/storage/emulated/10/Documents'",
                        "-type",
                        "f",
                        "-print0",
                    ) -> "$file\u0000/storage/emulated/10/Documents/.cache/x\u0000"
                    listOf("shell", "realpath", q) -> file
                    listOf("shell", "test", "-f", q) -> ""
                    listOf("shell", "stat", "-c", "'%s %Y'", q) -> "13 10000"
                    listOf("shell", "sha256sum", "<", q) -> "a".repeat(64) + "  -"
                    else -> error("Unexpected command: $args")
                }
            Reply(0, out, "")
        }
        val item = provider.inventory("Documents").single { !it.directory }
        val part = provider.inspect(item).parts.single()
        assertEquals(file, part.path)
        assertEquals(13L, part.size)
        assertEquals(10000L, part.modifiedSeconds)
    }

    @Test
    fun execOutReceivesTheLiteralDevicePath() = runBlocking {
        for (path in listOf("/data/app/~~fixture/example.app-abc==/base.apk", file)) {
            val provider = source { args ->
                when (args) {
                    listOf("shell", "am", "get-current-user") -> Reply(0, "10", "")
                    listOf("exec-out", "cat", path) -> Reply(0, "", "")
                    else -> error("Unexpected command: $args")
                }
            }
            provider.copy(Part(path, 0, "a".repeat(64)), Path.of("unused-test-output")) {}
        }
    }

    @Test
    fun profileSwitchBlocksInventoryBeforeReadingFiles() {
        val provider = source { args ->
            assertEquals(listOf("shell", "am", "get-current-user"), args)
            Reply(0, "11", "")
        }
        assertThrows(SessionLost::class.java) { runBlocking { provider.inventory("Documents") } }
    }

    @Test
    fun missingSplitStopsPlanningBeforeTransfer() {
        val provider = source { args ->
            Reply(
                0,
                when {
                    args.last() == "get-current-user" -> "10"
                    "path" in args -> "package:/data/app/base.apk"
                    "dumpsys" in args -> "splits=[base, config.lang]"
                    else -> error("Unexpected command")
                },
                "",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { provider.inspect(Choice("example.app", "User apps")) }
        }
    }
}
