package local.androidbackup.backup

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.core.DeviceSession
import local.androidbackup.restore.importDirectory
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicStorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder = "/storage/ABCD-1234/Documents"
    private val dump = """
        VolumeInfo{public:8,1}:
          type=PUBLIC mountUserId=10
          state=MOUNTED fsUuid=ABCD-1234
          path=/storage/ABCD-1234
    """.trimIndent()

    @Test fun globAndVolumeScopeAreStrict() {
        val rules = Exclusions(listOf("*.tmp", "private?", "literal[1]"))
        assertTrue(rules.excludes("Documents/private1/keep.txt"))
        assertTrue(rules.excludes("DCIM/file.tmp"))
        assertFalse(rules.excludes("DCIM/file.tmp2"))
        assertFalse(rules.excludes("DCIM/private"))
        assertTrue(rules.excludes("Documents/literal[1]"))
        assertThrows(IllegalArgumentException::class.java) { Exclusions(listOf("../*")) }
        assertEquals(setOf("ABCD-1234"), mountedVolumes(dump, 10))
        assertTrue(mountedVolumes(dump, 0).isEmpty())
        assertTrue(mountedVolumes(dump.replace("MOUNTED", "UNMOUNTED"), 10).isEmpty())
        assertTrue(mountedVolumes(dump.replace("path=/storage", "path=/data"), 10).isEmpty())
    }

    @Test fun cardSelectionRechecksMountAndExcludesNestedFilesBeforeStat() = runBlocking {
        var mounted = true
        val runner = CommandRunner { req ->
            val a = req.args
            val out = when {
                "devices" in a -> "List of devices attached\np device transport_id:4"
                "get-serialno" in a -> "p"
                "get-current-user" in a -> "10"
                "mount" in a -> if (mounted) dump else ""
                "realpath" in a -> a.last().trim('\'')
                a.last().startsWith("if [ -d") -> if (folder in a.last()) "dir" else "missing"
                "find" in a && "d" in a -> "$folder\u0000$folder/skip\u0000"
                "find" in a -> "$folder/a\u0000$folder/b.tmp\u0000$folder/skip/c\u0000"
                "test" in a -> ""
                "stat" in a -> "1 99"
                else -> error("Unexpected ADB command")
            }
            Reply(0, out, "")
        }
        val source = BackupSource(DeviceSession("p", 4), 10, Installation(Path.of("adb"), "1", null), runner,
            exclusions = Exclusions(listOf("*.tmp", "skip")))
        val items = source.inventory(REMOVABLE)
        assertEquals(listOf(folder, "$folder/a"), items.map { it.id })
        assertEquals("$folder/a", source.describe(items.first()).files.single().path)
        assertTrue(runCatching { source.describe(Choice("$folder/b.tmp", REMOVABLE)) }.isFailure)
        mounted = false
        assertTrue(runCatching { source.describe(items.first()) }.isFailure)
    }

    @Test fun portableCardSnapshotMapsToDistinctPublicSubfolder() = runBlocking {
        val capture = Capture(Choice(folder, REMOVABLE, true), listOf(Part("$folder/a", 0,
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")), directories = listOf(folder))
        val saved = DirectoryBackup().write(temp.root.toPath(), BackupPlan("p", 10, emptyMap(), listOf(capture)),
            { _, path, _ -> Files.write(path, byteArrayOf()) }, { capture }, {})
        val snapshot = importDirectory(saved.directory)
        assertEquals("Documents/Volume-ABCD-1234/a", snapshot.items.last().id)
        assertEquals("$folder/a", snapshot.items.last().parts.single().part.path)
        val manifest = saved.directory.resolve("manifest.json")
        Files.writeString(manifest, Files.readString(manifest).replace("ABCD-1234", ".."))
        assertTrue(runCatching { importDirectory(saved.directory) }.isFailure)
    }

    private inner class VolumeRunner : CommandRunner {
        var calls = 0
        var sessions = 0
        var mounts = 0
        var streams = 0
        var fail = false
        var report = dump
        var now = 0L
        val source = BackupSource(DeviceSession("p", 4), 10, Installation(Path.of("adb"), "1", null), this)
        val copy = source.batchCopier { now }
        val card = Part("$folder/photo", 0, "a".repeat(64))
        val output = temp.root.toPath().resolve("unused")

        override suspend fun execute(request: Command): Reply {
            calls++
            val args = request.args
            if ("devices" !in args) assertEquals(listOf("-t", "4"), args.take(2))
            val out = when {
                "devices" in args -> { sessions++; "List of devices attached\np device transport_id:4" }
                "get-serialno" in args -> "p"
                "get-current-user" in args -> "10"
                "mount" in args -> { mounts++; report }
                "exec-out" in args -> {
                    streams++
                    if (fail) return Reply(1, "", "read failed")
                    ""
                }
                else -> error("Unexpected command")
            }
            return Reply(0, out, "")
        }
    }

    @Test fun cardMountIsQueriedOncePerBatch() = runBlocking {
        with(VolumeRunner()) {
            repeat(320) { copy(card.copy(path = "$folder/photo$it"), output) {} }
            assertEquals(320, streams)
            assertEquals(10, sessions)
            assertEquals("Total commands: $calls", 10, mounts)
            assertEquals(360, calls)
        }
    }

    @Test fun mixedTransfersCheckMembershipAndExpireWithSession() = runBlocking {
        with(VolumeRunner()) {
            val primary = card.copy(path = "/storage/emulated/10/Documents/photo")
            copy(primary, output) {}
            assertEquals(0, mounts)
            now = 1_999_999_999L
            copy(card, output) {}
            now++
            report = dump.replace("mountUserId=10", "mountUserId=0")
            assertTrue(runCatching { copy(card, output) {} }.isFailure)
            assertEquals(2, streams)
            assertEquals(2, mounts)
            report = dump
            copy(card, output) {}
            val other = card.copy(path = "/storage/ABCD-0000/Documents/photo")
            assertTrue(runCatching { copy(other, output) {} }.isFailure)
            assertEquals(3, mounts)
            assertEquals(3, streams)
        }
    }

    @Test fun transferFailureAndNewCopierCannotReusePriorMounts() = runBlocking {
        with(VolumeRunner()) {
            copy(card, output) {}
            fail = true
            assertTrue(runCatching { copy(card, output) {} }.exceptionOrNull() is AdbFailure)
            fail = false
            report = ""
            assertTrue(runCatching { copy(card, output) {} }.isFailure)
            assertEquals(2, sessions)
            assertEquals(2, mounts)
            report = dump
            copy(card, output) {}
            assertEquals(3, mounts)
            source.batchCopier { now }(card, output) {}
            source.copy(card, output) {}
            assertEquals(5, mounts)
        }
    }
}
