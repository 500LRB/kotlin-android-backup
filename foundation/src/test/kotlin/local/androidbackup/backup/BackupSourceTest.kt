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
                    ) -> "$file\u0000/storage/emulated/10/Documents/.cache/x\u0000" +
                        "/storage/emulated/10/Documents/line\nbreak.txt\u0000"
                    listOf("shell", "realpath", q) -> file
                    listOf("shell", "test", "-f", q) -> ""
                    listOf("shell", "stat", "-c", "'%s %Y'", q) -> "13 10000"
                    listOf("shell", "sha256sum", "<", q) -> "a".repeat(64) + "  -"
                    else -> error("Unexpected command: $args")
                }
            Reply(0, out, "")
        }
        val choices = provider.inventory("Documents")
        val item = choices.single { !it.directory }
        val part = provider.inspect(item).parts.single()
        assertEquals(file, part.path)
        assertEquals(13L, part.size)
        assertEquals(10000L, part.modifiedSeconds)
        val folder = provider.inspect(choices.single { it.directory })
        assertEquals(listOf(part), folder.parts)
        assertEquals(1, folder.skippedUnsafePaths)
    }

    @Test
    fun largeListingsAndBatchesUseBoundedReadOnlyCommands() = runBlocking {
        val folder = "/storage/emulated/10/Documents"
        val paths = listOf(file, "$folder/sample.txt").sorted()
        val requests = mutableListOf<Command>()
        val runner = CommandRunner { req ->
            requests += req
            val command = req.args.drop(2)
            val output = when {
                req.args == listOf("devices", "-l") -> "List of devices attached\nphone device transport_id:7"
                command == listOf("get-serialno") -> "phone"
                "get-current-user" in command -> "10"
                "realpath" in command -> folder
                "find" in command && "d" in command -> "$folder\u0000"
                "find" in command -> paths.joinToString("\u0000", postfix = "\u0000")
                command == listOf("shell", "-T", "sh") -> {
                    val input = requireNotNull(req.input)
                    assertTrue(input.contains("O'\\''Brien \$test.txt'"))
                    assertTrue(input.contains("realpath \"\$p\""))
                    if (input.contains("stat")) "42 10\n4 11" else List(2) { "a".repeat(64) + "  -" }.joinToString("\n")
                }
                else -> error("Unexpected command: $command")
            }
            Reply(0, output, "")
        }
        val provider = BackupSource(DeviceSession("phone", 7), 10, Installation(Path.of("adb"), "1.0.41", null),
            runner, allowLargeBackups = true)
        val capture = provider.inspect(Choice(folder, "Documents", directory = true))
        assertEquals(paths, capture.parts.map { it.path })
        assertEquals(listOf(42L, 4L), capture.parts.map { it.size })
        assertEquals(2, requests.count { it.input != null })
        assertEquals(listOf(16 * 1024 * 1024, 16 * 1024 * 1024), requests.filter { "find" in it.args }.map { it.stdoutLimit })
    }

    @Test
    fun legacyOwnerUsesExplicitProfileCanonicalPathAndIndependentReadback() = runBlocking {
        val path = "/mnt/sdcard/Documents/a"
        var reads = 0
        var active = 0
        val runner = CommandRunner { req ->
            val args = req.args.drop(2)
            if ("devices" !in req.args) assertEquals(listOf("-t", "7"), req.args.take(2))
            val out = when {
                "devices" in req.args -> "List of devices attached\nphone device transport_id:7"
                "get-serialno" in args -> "phone"
                "dumpsys" in args -> "mCurrentUser=$active"
                "readlink" in args -> path
                args.last().contains("echo regular") -> "regular"
                "wc" in args -> "3"
                "exec-out" in args -> {
                    reads++
                    assertEquals(path, args.last())
                    java.nio.file.Files.writeString(requireNotNull(req.transfer).file, "abc")
                    ""
                }
                else -> return@CommandRunner Reply(1, "", "missing")
            }
            Reply(0, out, "")
        }
        val provider = BackupSource(DeviceSession("phone", 7), 0, Installation(Path.of("adb"), "1", null),
            runner, experimentalLegacyProfile = true, api = 8, legacyRoot = "/mnt/sdcard")
        val choice = Choice(path, "Documents")
        val part = provider.inspect(choice).parts.single()
        assertNull(part.modifiedSeconds)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", part.hash)
        assertEquals(1, reads)
        active = 10
        assertTrue(runCatching { provider.inspect(choice) }.exceptionOrNull() is SessionLost)
        assertEquals(1, reads)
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
