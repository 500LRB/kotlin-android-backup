package local.androidbackup.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.*
import local.androidbackup.restore.importDirectory
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppPreviewsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val bytes = javaClass.getResourceAsStream("/field-notes.apk")!!.use { it.readBytes() }
    private val app = Choice("example.notes", "User apps")
    private val base = FileInfo("/data/app/base.apk", bytes.size.toLong(), 123)
    private val item = Capture(app, listOf(Part(base.path, base.size, digest(bytes), 123)), "12")
    private val session = DeviceSession("fixture", 7)
    private val key = "a".repeat(64)
    private val info = Inspection(session, mapOf("Current user" to "0", "Model" to "Test"),
        RootState.UNKNOWN, 1, emptyList(), key)
    private val store get() = DeviceProfiles(tmp.root.toPath().resolve("profiles"))
    private var downloads = 0
    private val source = BackupSource(session, 0, Installation(Path.of("adb"), "1", null),
        CommandRunner { request ->
            val reply = when {
                request.args == listOf("devices", "-l") -> "List of devices attached\nfixture device transport_id:7"
                "get-serialno" in request.args -> session.serial
                "get-current-user" in request.args -> "0"
                "realpath" in request.args -> base.path
                "sha256sum" in request.args -> digest(bytes)
                "exec-out" in request.args -> {
                    assertEquals(base.path, request.args.last())
                    downloads++
                    Files.write(requireNotNull(request.transfer).file, bytes)
                    ""
                }
                else -> error("Unexpected command")
            }
            Reply(0, reply, "")
        })

    @Test
    fun selectionCachesOnceAndReconnectChecksDevicePackageVersionAndSource() = runBlocking {
        store.remember(info)
        val first = ApkPreviews(source, store, key)
        assertNull(first.load(app, "12", listOf(base), selected = false))
        assertEquals(0, downloads)
        assertEquals("Field Notes", first.load(app, "12", listOf(base), selected = true)?.name)
        assertNotNull(first.reviewed(item)?.icon)
        assertNull(first.reviewed(item.copy(parts = listOf(item.parts.single().copy(hash = "0".repeat(64))))))
        assertEquals(1, downloads)

        val reconnect = ApkPreviews(source, store, key)
        assertEquals(listOf(app), reconnect.candidates(listOf(app, app.copy(id = "other"))))
        assertNotNull(reconnect.load(app, "12", listOf(base), selected = false)?.icon)
        assertEquals("Field Notes", reconnect.load(app, "12", listOf(base), selected = true)?.name)
        assertNull(reconnect.load(app.copy(id = "other"), "12", listOf(base), false))
        assertNull(reconnect.load(app, "13", listOf(base), false))
        assertTrue(reconnect.load(app, "12", listOf(base.copy(modifiedSeconds = 456)), false)!!.provisional)
        assertNull(reconnect.load(app, "12", listOf(base.copy(path = "/other/variant.apk")), false))
        val other = "b".repeat(64)
        store.remember(info.copy(profileKey = other))
        val second = ApkPreviews(source, store, other)
        assertEquals(listOf(app), second.candidates(listOf(app)))
        assertTrue(second.load(app, "12", listOf(base), false)!!.provisional)
        assertFalse(second.load(app, "12", listOf(base), true)!!.provisional)
        assertNull(ApkPreviews(source, store, other, "fr").load(app, "12", listOf(base), false))
        assertNull(second.load(app, "12", listOf(base, base.copy(path = "/variant/split.apk")), false))
        assertEquals(1, downloads)
        assertNotNull(reconnect.load(app, "13", listOf(base), true))
        assertEquals(2, downloads)
        store.remove(key)
        assertEquals(other, store.list().single().key)
        assertNotNull(ApkPreviews(source, store, other).load(app, "13", listOf(base), false))
        store.clearPreviews()
        assertEquals(other, store.list().single().key)
        assertNull(ApkPreviews(source, store, other).load(app, "13", listOf(base), false))
        assertNull(ApkPreviews(source, store, key).load(app, "13", listOf(base), false))
    }

    @Test
    fun migratedHintWithDifferentHashCannotEnterASnapshotOrAvoidRefresh() = runBlocking {
        store.remember(info)
        val id = digest(app.id.encodeToByteArray())
        val fingerprint = digest(listOf(key, app.id, app.category, "12", base.path, base.size, 123)
            .joinToString("\n", postfix = "\n").encodeToByteArray())
        val old = tmp.root.resolve("profiles/$key-$id.app")
        old.writeText("source=$fingerprint\nsha256=${"0".repeat(64)}\nlabel=Other variant\n")
        val previews = ApkPreviews(source, store, key)
        assertEquals("Other variant", previews.load(app, "12", listOf(base), false)?.name)
        assertFalse(old.exists())
        assertNull(previews.reviewed(item))
        assertEquals("Field Notes", previews.load(app, "12", listOf(base), true)?.name)
        assertEquals(1, downloads)
        assertEquals("Field Notes", previews.fromCapture(item, null)?.label)
    }

    @Test
    fun verifiedLocalApkPopulatesCacheAndPortablePreviewWithoutDownloadOrRestoreParsing() = runBlocking {
        store.remember(info)
        val previews = ApkPreviews(source, store, key)
        val directory = DirectoryBackup(previews = previews::fromCapture).write(
            tmp.root.toPath(), BackupPlan("source", 0, info.fields, listOf(item)),
            { _, path, _ -> Files.write(path, bytes) }, { item }, {},
        ).directory
        assertEquals(0, downloads)
        assertNotNull(ApkPreviews(source, store, key).load(app, "12", listOf(base), false)?.icon)
        store.remove(key)
        val moved = Files.move(directory, tmp.root.toPath().resolve("moved"))
        val restored = importDirectory(moved).items.single()
        assertEquals(app.id, restored.id)
        assertEquals("Field Notes", restored.preview?.label)
        assertNotNull(restored.loadBadge { throw AssertionError("Unexpected APK parse") }?.icon)
        assertEquals("Field Notes", restored.copy(preview = null).loadBadge()?.name)
        assertFalse(Files.readString(moved.resolve("manifest.json")).contains(key))
    }

    @Test
    fun largeApkSkipsPreviewTransferAndUsesVerifiedLocalCopy() = runBlocking {
        // ZipFile accepts a prefix before the ZIP. Preserve the binary manifest and resources.
        val large = ByteArray(16 * 1024 * 1024) + bytes
        val file = base.copy(size = large.size.toLong())
        val capture = item.copy(parts = listOf(Part(file.path, file.size, digest(large), 123)))
        store.remember(info)
        val previews = ApkPreviews(source, store, key)
        assertNull(previews.load(app, "12", listOf(file), true))
        val directory = DirectoryBackup(previews = previews::fromCapture).write(
            tmp.root.toPath(), BackupPlan("source", 0, info.fields, listOf(capture)),
            { _, path, _ -> Files.write(path, large) }, { capture }, {},
        ).directory
        val restored = importDirectory(directory).items.single()
        assertNull(readApkBadge(restored.parts.single().file))
        assertEquals("Field Notes", restored.loadBadge()?.name)
        assertNotNull(ApkPreviews(source, store, key).load(app, "12", listOf(file), false)?.icon)
        assertEquals(0, downloads)
    }

    @Test
    fun unreadableCacheAndUnsupportedApksDoNotPreventBackup() = runBlocking {
        store.remember(info)
        ApkPreviews(source, store, key).load(app, "12", listOf(base), true)
        val cache = tmp.root.resolve("profiles").listFiles()!!.single { it.extension == "preview" }
        cache.writeBytes(ByteArray(32769))
        val previews = ApkPreviews(source, store, key)
        assertNull(previews.load(app, "12", listOf(base), false))
        val badBytes = ByteArray(bytes.size)
        val bad = item.copy(parts = listOf(item.parts.single().copy(hash = digest(badBytes))))
        val directory = DirectoryBackup(previews = previews::fromCapture).write(
            tmp.root.toPath(), BackupPlan("source", 0, info.fields, listOf(bad)),
            { _, path, _ -> Files.write(path, badBytes) }, { bad }, {},
        ).directory
        val restored = importDirectory(directory).items.single()
        assertNull(restored.preview)
        assertNull(restored.loadBadge())
        assertEquals(1, downloads)
    }
}
