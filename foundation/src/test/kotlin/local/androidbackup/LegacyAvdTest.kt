package local.androidbackup

import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.Connection
import local.androidbackup.device.AndroidBridge
import local.androidbackup.restore.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Opt in only on a disposable API 22 AVD. Leaves two synthetic files on its virtual card. */
class LegacyAvdTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun toolboxBackupAndKeepBoth() = runBlocking {
        val serial = System.getenv("ANDROID_BACKUP_DISPOSABLE_API22")
        assumeTrue("No disposable API 22 emulator designated", serial != null)
        require(serial.matches(Regex("emulator-[0-9]+")))
        val runner = HostRunner()
        val local = tmp.root.toPath()
        val locations = Locations(System.getProperty("os.name").startsWith("Windows"), local, local, System.getenv())
        val adb = Discovery(locations, runner).find(null)
        val bridge = AndroidBridge(adb, runner)
        val roster = bridge.devices()
        val device = roster.devices.single { it.serial == serial && it.connection == Connection.EMULATOR }
        val target = requireNotNull(roster.target(device))
        val prefix = listOf("-t", target.transportId.toString())
        val info = bridge.inspect(target, false, experimentalLegacy = true) {}
        assertEquals("1", runner.execute(Command(adb.path, prefix + listOf("shell", "getprop", "ro.kernel.qemu"))).checked())
        assertEquals("22", info.fields["API level"])
        assertEquals("0", info.fields["Current user"])
        assertEquals("/storage/sdcard", info.fields["Legacy storage"])
        val source = BackupSource(target, 0, adb, runner, experimentalLegacyProfile = true,
            api = 22, legacyRoot = info.fields["Legacy storage"])
        suspend fun command(vararg args: String) {
            source.validate()
            source.validateStorage()
            runner.execute(Command(adb.path, prefix + args)).checked()
        }

        val name = "O'Brien \$ " + UUID.randomUUID() + ".bin"
        val path = "/storage/sdcard/Documents/$name"
        val original = ByteArray(8192) { it.toByte() }
        val conflict = "still here".toByteArray()
        val seed = tmp.newFile().toPath()
        command("push", Files.write(seed, original).toString(), path)
        val file = source.inventory("Documents").single { it.id == path }
        val app = source.inventory("System apps").single { it.id == "com.android.settings" }
        val plan = BackupPlan(target.serial, 0, info.fields, listOf(source.inspect(file), source.inspect(app)))
        val result = DirectoryBackup().write(tmp.newFolder().toPath(), plan, source.batchCopier(), source::inspect, {})
        val contents = importDirectory(result.directory)
        val item = contents.items.single { it.kind == Kind.FILE }
        assertEquals("Documents/$name", item.id)
        assertArrayEquals(original, Files.readAllBytes(item.parts.single().file))
        assertEquals(app.id, contents.items.single { it.kind == Kind.APK }.id)

        // Change only this run's synthetic file after the snapshot. Never install the system APK.
        command("push", Files.write(seed, conflict).toString(), path)
        val engine = RestoreEngine(info, 0, adb, runner, experimentalLegacyProfile = true)
        val review = engine.review(contents.items) {}
        val row = review.single { it.item == item }
        assertTrue(row.reason, Decision.BOTH in row.options)
        assertTrue(row.interactiveMove && row.hostReadback)
        assertEquals(listOf(Decision.SKIP), review.single { it.item.kind == Kind.APK }.options)
        val outcomes = mutableListOf<ItemResult>()
        val choices = mapOf(item.id to Decision.BOTH, app.id to Decision.SKIP)
        engine.execute(review, choices, {}, { outcomes.add(it) })
        assertTrue(outcomes.any { it.item == item.id + ".restored" && it.outcome == "Verified" })
        command("pull", path, seed.toString())
        assertArrayEquals(conflict, Files.readAllBytes(seed))
        command("pull", "$path.restored", seed.toString())
        assertArrayEquals(original, Files.readAllBytes(seed))
    }
}
