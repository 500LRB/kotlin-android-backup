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
    private val originalTimestamp = 1_700_000_000L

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
                            listOf(part("$source/test file.txt").copy(modifiedSeconds = originalTimestamp)),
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
        val times = mutableMapOf<String, Long>()
        val localPushes = mutableListOf<Path>()
        val dirs = mutableSetOf("/storage/emulated/0", "/storage/emulated/0/Documents")
        var writes = 0
        var currentUser = "0"
        var installed = false
        var damagePush = false
        var hasSha = true
        var probe = "ok"
        var moveHelp = "mv [-fn]"
        var race = false
        var rejectTimestamp = false
        var timestampWrites = 0
        var signerPulls = 0
        var installedHashes = 0

        fun engine(api: String = "34", legacy: Boolean = false, space: (Path) -> Long = { Long.MAX_VALUE }) =
            RestoreEngine(
                Inspection(session, mapOf("API level" to api), RootState.UNKNOWN, 0, emptyList()),
                0,
                Installation(Path.of("adb"), "1.0.41", null),
                this,
                experimentalLegacyProfile = legacy, usableStagingSpace = space,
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
                        val arguments = a.drop(1).dropWhile { it == "-r" }
                        assertEquals(listOf("--user", "0"), arguments.take(2))
                        assertEquals(4, arguments.size)
                        writes++
                        installed = true
                        for ((i, name) in listOf("base", "feature").withIndex()) files[
                            "/data/app/$name.apk"] = Files.readAllBytes(Path.of(arguments[i + 2]))
                        "Success"
                    }
                    "exec-out" -> {
                        if (a.last() == "/dev/null") return Reply(0, probe, "")
                        signerPulls++
                        Files.write(requireNotNull(request.transfer).file, files.getValue(a.last()))
                        ""
                    }
                    "push" -> {
                        writes++
                        localPushes += listOf(Path.of(a[1]))
                        files[a.last()] =
                            if (damagePush) byteArrayOf(0) else Files.readAllBytes(Path.of(a[1]))
                        ""
                    }
                    "shell" ->
                        when (a[1]) {
                            "-T" -> {
                                assertEquals("sh", a[2])
                                val script = requireNotNull(request.input)
                                val parts = listOf("/data/app/base.apk", "/data/app/feature.apk")
                                if (script.contains("sha256sum")) installedHashes += parts.size
                                parts.joinToString("\n") {
                                    val bytes = files.getValue(it)
                                    if (script.contains("stat")) "${bytes.size} 123" else hash(bytes) + "  -"
                                }
                            }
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
                                if ("--help" in a) return Reply(0, moveHelp, "")
                                if ("-i" in a) assertEquals(listOf("<", "/dev/null"), a.takeLast(2))
                                writes++
                                val from = path(a[3])
                                val to = path(a[4])
                                if (race && "-i" in a) {
                                    files[to] = "appeared".toByteArray()
                                    return Reply(0, "overwrite?", "")
                                }
                                files[to] = files.remove(from)!!
                                times.remove(from)?.let { times[to] = it }
                                ""
                            }
                            "rm" -> {
                                files.remove(path(a.last()))
                                ""
                            }
                            "sha256sum" -> if (!hasSha) "sha256sum: not found" else hash(if (a.last() == "/dev/null") byteArrayOf() else files.getValue(path(a.last()))) + "  -"
                            "stat" -> if (a[3] == "'%Y'") times[path(a.last())]?.toString().orEmpty()
                                else "${files.getValue(path(a.last())).size} 123"
                            "TZ=UTC0" -> {
                                assertEquals(listOf("touch", "-c", "-m", "-t", "202311142213.20"), a.subList(2, 7))
                                assertTrue(path(a.last()).substringAfterLast('/').startsWith(".restore-"))
                                timestampWrites++
                                if (rejectTimestamp) return Reply(1, "", "unsupported")
                                times[path(a.last())] = originalTimestamp
                                ""
                            }
                            "test" -> ""
                            else -> {
                                if (a[1].endsWith("&& echo regular")) return Reply(0, "regular", "")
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
        val directory = backup()
        val manifest = directory.resolve("manifest.json")
        Files.writeString(manifest, Files.readString(manifest).replaceFirst(
            "\"category\":", "\"preview\":{\"thumbnail\":{\"file\":\"icon-0.png\",\"size\":100}},\"category\":"
        ))
        val snapshot = importDirectory(directory)
        assertEquals(1, snapshot.discardedPreviews)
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
        assertEquals(originalTimestamp, target.times["$document.restored"])
        assertTrue("/storage/emulated/0/Documents/empty" in target.dirs)
        assertTrue("Verifying installed APKs" in phases && "Verifying restored file" in phases)
        assertEquals(3, results.count { it.outcome == "Verified" })
    }

    @Test
    fun legacyMoveAndReadbackAreProbedBeforeWritesAndNeverClobberNewFiles() = runBlocking {
        val file = importDirectory(backup()).items.single { it.kind == Kind.FILE }
        val target = Target().apply {
            hasSha = false
            moveHelp = "usage: mv [-fiv] source target"
        }
        val engine = target.engine("22", legacy = true)
        suspend fun review() = engine.review(listOf(file)) {}.single()
        target.probe = "incomplete"
        assertEquals(listOf(Decision.SKIP), review().options)
        target.probe = "ok"
        target.moveHelp = "mv: unknown option -n"
        assertEquals(listOf(Decision.SKIP), review().options)
        target.moveHelp = "usage: mv [-fiv] source target"
        val plan = listOf(review())
        assertTrue(plan.single().interactiveMove)
        assertTrue(plan.single().hostReadback)
        assertEquals(0, target.writes)
        suspend fun execute() = engine.execute(plan, mapOf(file.id to Decision.RESTORE), {}, {})
        target.damagePush = true
        assertTrue(runCatching { execute() }.isFailure)
        assertTrue(target.files.isEmpty())
        target.damagePush = false
        target.race = true
        assertTrue(runCatching { execute() }.isFailure)
        assertArrayEquals("appeared".toByteArray(), target.files.getValue(document))
        target.race = false
        val conflict = review()
        assertTrue(Decision.BOTH in conflict.options)
        engine.execute(listOf(conflict), mapOf(file.id to Decision.BOTH), {}, {})
        assertArrayEquals(body, target.files.getValue("$document.restored"))
        assertArrayEquals("appeared".toByteArray(), target.files.getValue(document))
    }

    @Test
    fun packageHelpMustAdvertiseScopeOnTheActualInstallCommand() {
        val help = "pm install [-lrtsfd] [PATH]\npm uninstall [-k] [--user USER_ID] PACKAGE"
        assertFalse(supportsLegacyInstall(help, scoped = true, splits = false))
        assertTrue(supportsLegacyInstall(help, scoped = false, splits = false))
        val scoped = "usage: pm install [--user USER_ID] [PATH]\npm install-create [--user USER_ID]"
        assertTrue(supportsLegacyInstall(scoped, scoped = true, splits = false))
        assertFalse(supportsLegacyInstall(scoped, scoped = true, splits = true))
        assertTrue(supportsLegacyInstall("$scoped\npm install-write SESSION_ID SPLIT\npm install-commit SESSION_ID",
            scoped = true, splits = true))
    }

    @Test
    fun legacyRestoreRequiresOptInAndRejectsSplitsButVerifiesSharedFiles() = runBlocking {
        val snapshot = importDirectory(backup())
        val target = Target()
        val file = snapshot.items.single { it.kind == Kind.FILE }
        assertEquals(listOf(Decision.SKIP), target.engine("19").review(listOf(file)) {}.single().options)
        val engine = target.engine("19", legacy = true)
        val app = snapshot.items.single { it.kind == Kind.APK }
        assertTrue(engine.review(listOf(app)) {}.single().reason.contains("Split APK"))
        val plan = engine.review(listOf(file)) {}
        assertTrue(plan.single().reason, Decision.RESTORE in plan.single().options)
        assertEquals(0, target.writes)
        engine.execute(plan, mapOf(file.id to Decision.RESTORE), {}, {})
        assertArrayEquals(body, target.files[document])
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

    @Test
    fun timestampLimitsWarnAndOlderManifestsRestoreWithoutTouch() = runBlocking {
        val root = backup()
        val target = Target().apply { rejectTimestamp = true }
        val engine = target.engine()
        val file = importDirectory(root).items.single { it.kind == Kind.FILE }
        assertEquals(originalTimestamp, file.parts.single().part.modifiedSeconds)
        val results = mutableListOf<ItemResult>()
        engine.execute(engine.review(listOf(file)) {}, mapOf(file.id to Decision.RESTORE), {}, results::add)
        assertArrayEquals(body, target.files[document])
        assertEquals("Verified with warnings", results.single().outcome)
        assertTrue(results.single().warning.orEmpty().contains("modification time"))

        val manifest = root.resolve("manifest.json")
        Files.writeString(manifest, Files.readString(manifest).replace(Regex(",\"modifiedSeconds\":(?:null|-?[0-9]+)"), ""))
        val older = importDirectory(root).items.single { it.kind == Kind.FILE }
        assertNull(older.parts.single().part.modifiedSeconds)
        val fresh = Target()
        val anotherEngine = fresh.engine()
        anotherEngine.execute(anotherEngine.review(listOf(older)) {}, mapOf(older.id to Decision.RESTORE), {}, {})
        assertArrayEquals(body, fresh.files[document])
        assertEquals(0, fresh.timestampWrites)
    }

    @Test
    fun restorePreflightsSelectedBytesAndUsesChosenStagingDirectory() = runBlocking {
        val file = importDirectory(backup()).items.single { it.kind == Kind.FILE }
        val target = Target()
        val staging = tmp.newFolder("alternate").toPath().toRealPath()
        var free = body.size.toLong() - 1
        val engine = target.engine(space = { path -> assertEquals(staging, path); free })
        val review = engine.review(listOf(file)) {}
        val decisions = mapOf(file.id to Decision.RESTORE)
        assertEquals(body.size.toLong(), restoreStagingBytes(review, decisions))
        val failure = runCatching { engine.execute(review, decisions, {}, {}, {}, staging) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("requires ${body.size} bytes"))
        assertEquals(0, target.writes)
        assertEquals(0, staging.toFile().list()!!.size)
        free++
        engine.execute(review, decisions, {}, {}, {}, staging)
        assertTrue(target.localPushes.single().startsWith(staging))
        assertEquals(0, staging.toFile().list()!!.size)
    }

    @Test
    fun replacementReusesVerifiedSignersButRechecksInstalledBytesBeforeWriting() = runBlocking {
        val item = importDirectory(backup()).items.single { it.kind == Kind.APK }
        fun installedTarget() = Target().apply {
            installed = true
            files["/data/app/base.apk"] = apk("base")
            files["/data/app/feature.apk"] = apk("base") // same signer, a different installed set
        }
        val target = installedTarget()
        val engine = target.engine()
        val plan = engine.review(listOf(item)) {}
        assertTrue(Decision.REPLACE in plan.single().options)
        engine.execute(plan, mapOf(item.id to Decision.REPLACE), {}, {})
        assertEquals(1, target.signerPulls)
        assertEquals(8, target.installedHashes) // two components at review, preflight, write boundary and readback
        assertEquals(1, target.writes)

        val changed = installedTarget()
        val secondEngine = changed.engine()
        val reviewed = secondEngine.review(listOf(item)) {}
        val result = runCatching {
            secondEngine.execute(reviewed, mapOf(item.id to Decision.REPLACE), { progress ->
                if (progress.phase == "Rechecking target") changed.files["/data/app/feature.apk"] = body
            }, {})
        }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Target changed"))
        assertEquals(0, changed.writes)
        assertEquals(1, changed.signerPulls)
    }
}
