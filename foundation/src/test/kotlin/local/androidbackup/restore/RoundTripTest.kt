package local.androidbackup.restore

import java.nio.file.*
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundTripTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app = "example.restorefixture"
    private val session = DeviceSession("target", 7)
    private val document = "/storage/emulated/0/Documents/test file.txt"

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private val body = "fixture".toByteArray()

    private fun apk(name: String) =
        javaClass.getResourceAsStream("/restore/$name.apk")!!.use { it.readBytes() }

    private suspend fun backup(): Path {
        val source = "/storage/emulated/10/Documents"
        val bytes =
            mapOf(
                "/data/app/base.apk" to apk("base"),
                "/data/app/feature.apk" to apk("feature"),
                "$source/test file.txt" to body,
            )
        fun part(path: String) = bytes.getValue(path).let { Part(path, it.size.toLong(), hash(it)) }
        val plan =
            BackupPlan(
                "original",
                10,
                emptyMap(),
                listOf(
                    Capture(
                        Choice(app, "User apps"),
                        listOf(part("/data/app/base.apk"), part("/data/app/feature.apk")),
                        version = "1",
                        splitNames = listOf("base", "feature"),
                    ),
                    Capture(
                        Choice(source, "Documents", true),
                        listOf(part("$source/test file.txt")),
                        directories = listOf(source, "$source/empty"),
                    ),
                ),
            )
        return DirectoryBackup()
            .write(
                tmp.root.toPath(),
                plan,
                { p, file, _ -> Files.write(file, bytes.getValue(p.path)) },
                { c -> plan.items.single { it.choice == c } },
                {},
            )
            .directory
    }

    private inner class Target : CommandRunner {
        val files = mutableMapOf<String, ByteArray>()
        val dirs = mutableSetOf("/storage/emulated/0", "/storage/emulated/0/Documents")
        var writes = 0
        var currentUser = "0"
        var installed = false
        var damagePush = false

        fun engine(api: String = "34") =
            RestoreEngine(
                Inspection(session, mapOf("API level" to api), RootState.UNKNOWN, 0, emptyList()),
                0,
                Installation(Path.of("adb"), "1.0.41", null),
                this,
            )

        override suspend fun execute(request: Command): Reply {
            if (request.args == listOf("devices", "-l"))
                return Reply(0, "List of devices attached\ntarget device transport_id:7", "")
            assertEquals(listOf("-t", "7"), request.args.take(2))
            val a = request.args.drop(2)
            fun path(s: String) = s.removeSurrounding("'")
            val out =
                when (a.first()) {
                    "get-serialno" -> "target"
                    "install-multiple" -> {
                        assertEquals(listOf("--user", "0"), a.subList(1, 3))
                        assertEquals(5, a.size)
                        writes++
                        installed = true
                        for ((i, name) in listOf("base", "feature").withIndex()) files[
                            "/data/app/$name.apk"] = Files.readAllBytes(Path.of(a[i + 3]))
                        "Success"
                    }
                    "push" -> {
                        writes++
                        files[a.last()] =
                            if (damagePush) byteArrayOf(0) else Files.readAllBytes(Path.of(a[1]))
                        ""
                    }
                    "shell" ->
                        when (a[1]) {
                            "am" -> currentUser
                            "pm" ->
                                if (a[2] == "list") {
                                    if (installed) "package:$app" else ""
                                } else "package:/data/app/base.apk\npackage:/data/app/feature.apk"
                            "dumpsys" ->
                                if (installed) "versionCode=1\nsplits=[base, feature]"
                                else "Unable to find package"
                            "realpath" -> path(a.last())
                            "df" ->
                                "Filesystem 1K-blocks Used Available Use% Mounted on\n/data 4096 0 4096 0% /data"
                            "mkdir" -> {
                                dirs.add(path(a.last()))
                                writes++
                                ""
                            }
                            "mv" -> {
                                writes++
                                files[path(a.last())] = files.remove(path(a[a.lastIndex - 1]))!!
                                ""
                            }
                            "rm" -> {
                                files.remove(path(a.last()))
                                ""
                            }
                            "sha256sum" -> hash(files.getValue(path(a.last()))) + "  -"
                            "stat" -> "${files.getValue(path(a.last())).size} 123"
                            "test" -> ""
                            else -> {
                                check(a[1].startsWith("if [ -L "))
                                val target =
                                    path(a[1].substringAfter("if [ -L ").substringBefore(" ];"))
                                when (target) {
                                    in dirs -> "dir"
                                    in files -> "file"
                                    else -> "absent"
                                }
                            }
                        }
                    else -> error("Unexpected command: $a")
                }
            return Reply(0, out, "")
        }
    }

    @Test
    fun signedSplitAndFileRoundTripAcrossProfilesWithConflict() = runBlocking {
        val snapshot = importDirectory(backup())
        val target = Target()
        target.files[document] = "existing".toByteArray()
        val engine = target.engine()
        val plan = engine.review(snapshot.items) {}
        val decisions =
            plan.associate {
                it.item.id to if (it.item.kind == Kind.FILE) Decision.BOTH else it.options.first()
            }
        assertEquals(plan.first().reason, Decision.RESTORE, decisions[app])
        assertEquals(0, target.writes)
        val results = mutableListOf<ItemResult>()
        val phases = mutableListOf<String>()
        engine.execute(plan, decisions, { phases += it.phase }, results::add)
        assertTrue(target.installed)
        assertArrayEquals("existing".toByteArray(), target.files[document])
        assertArrayEquals(body, target.files["$document.restored"])
        assertTrue("/storage/emulated/0/Documents/empty" in target.dirs)
        assertTrue("Verifying installed APKs" in phases && "Verifying restored file" in phases)
        assertEquals(3, results.count { it.outcome == "Verified" })
    }

    @Test
    fun corruptedInputWrongProfileAndChangedConflictNeverWrite() = runBlocking {
        val root = backup()
        val snapshot = importDirectory(root)
        val target = Target()
        val engine = target.engine()
        val selected = snapshot.items.filter { it.kind == Kind.FILE }
        target.files[document] = "old".toByteArray()
        val plan = engine.review(selected) {}
        val choices = mapOf(selected.single().id to Decision.REPLACE)
        target.files[document] = "changed".toByteArray()
        assertTrue(runCatching { engine.execute(plan, choices, {}, {}) }.isFailure)
        val updated = engine.review(selected) {}
        target.currentUser = "10"
        assertTrue(runCatching { engine.execute(updated, choices, {}, {}) }.isFailure)
        target.currentUser = "0"
        val all = engine.review(snapshot.items) {}
        val allChoices =
            all.associate { it.item.id to it.options.first() }
                .toMutableMap()
                .apply { putAll(choices) }
        Files.write(selected.single().parts.single().file, byteArrayOf(1))
        assertTrue(runCatching { engine.execute(all, allChoices, {}, {}) }.isFailure)
        assertTrue(runCatching { importDirectory(root) }.isFailure)
        assertEquals(0, target.writes)
    }

    @Test
    fun replaceOnlyPublishesVerifiedContentAndRetryReconcilesTheResult() = runBlocking {
        val file = importDirectory(backup()).items.single { it.kind == Kind.FILE }
        val target = Target()
        val original = "original contents".toByteArray()
        target.files[document] = original
        val engine = target.engine()
        val review = engine.review(listOf(file)) {}
        val decision = mapOf(file.id to Decision.REPLACE)
        target.damagePush = true
        assertTrue(runCatching { engine.execute(review, decision, {}, {}) }.isFailure)
        assertArrayEquals(original, target.files[document])
        assertEquals(setOf(document), target.files.keys)
        target.damagePush = false
        engine.execute(review, decision, {}, {})
        assertArrayEquals(body, target.files[document])
        assertEquals(listOf(Decision.SKIP), engine.review(listOf(file)) {}.single().options)
    }

    @Test
    fun incompatibleAppsAndEscapingReferencesAreRejected() = runBlocking {
        val root = backup()
        val appItem = importDirectory(root).items.single { it.kind == Kind.APK }
        assertEquals(
            listOf(Decision.SKIP),
            Target().engine("23").review(listOf(appItem)) {}.single().options,
        )
        val manifest = root.resolve("manifest.json")
        val original = Files.readString(manifest)
        for (changed in
            listOf(
                original.replace("item-1-0.bin", "../item-1-0.bin"),
                original.replace("Documents/test file.txt", "Documents/../test file.txt"),
                original.replace("\"formatVersion\":1", "\"formatVersion\":2"),
            )) {
            Files.writeString(manifest, changed)
            assertTrue(runCatching { importDirectory(root) }.isFailure)
        }
    }
}
