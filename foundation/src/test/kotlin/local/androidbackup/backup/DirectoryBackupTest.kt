package local.androidbackup.backup

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus
import local.androidbackup.restore.importDirectory
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectoryBackupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root
        get() = tmp.root.toPath()

    private val bytes = byteArrayOf(0, -1, 10, 0)
    private val hash =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val item =
        Capture(
            Choice("example.app", "User apps"),
            listOf("base.apk", "split_config.apk").map { Part("/data/app/test/$it", 4, hash) },
            "12",
        )
    private val plan = BackupPlan("fixture", 10, mapOf("Model" to "Test"), listOf(item))

    private suspend fun write(
        copy: suspend (Part, Path, (Long) -> Unit) -> Unit,
        check: suspend (Choice) -> Capture = { item },
        event: (ExecutionEvent) -> Unit = {},
    ) = DirectoryBackup().write(root, plan, copy, check, {}, event)

    private fun committed() = root.toFile().listFiles()!!.count { it.name.startsWith("backup-") }

    @Test
    fun completeSnapshotContainsAllReviewedBytesAndPortableManifest() = runBlocking {
        val dest =
            write({ _, file, progress ->
                Files.write(file, bytes)
                progress(4)
            })
        val json =
            Json.parseToJsonElement(Files.readString(dest.directory.resolve("manifest.json")))
                .jsonObject
        val parts = json.getValue("items").jsonArray.single().jsonObject.getValue("parts").jsonArray
        assertEquals(2, parts.size)
        for (part in parts.map { it.jsonObject }) {
            assertEquals(hash, part.getValue("sha256").jsonPrimitive.content)
            assertArrayEquals(
                bytes,
                Files.readAllBytes(
                    dest.directory.resolve(part.getValue("file").jsonPrimitive.content)
                ),
            )
        }
    }

    @Test
    fun cancelledSnapshotCanReuseOnlyPreviouslyVerifiedParts() = runBlocking {
        val events = mutableListOf<ExecutionEvent>()
        val cancelled =
            runCatching {
                    write(
                        { part, file, _ ->
                            if (part.path.endsWith("config.apk"))
                                throw CancellationException("Cancelled")
                            Files.write(file, bytes)
                        },
                        event = events::add,
                    )
                }
                .exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(0, committed())
        assertTrue(
            events.any {
                it.component == item.parts.first().path && it.status == ExecutionStatus.VERIFIED
            }
        )
        assertEquals(ExecutionStatus.CANCELLED, events.last().status)
        assertEquals(item.parts.last().path, events.last().component)
        assertFalse(events.any { it.component == null && it.status == ExecutionStatus.VERIFIED })
        val recovery = interruptedBackups(root).entries.single()
        assertEquals("Cancelled", recovery.status)
        assertEquals(setOf(item.choice), recoveryChoices(root, recovery))
        assertTrue(recovery.matches(plan))
        assertFalse(recovery.matches(plan.copy(serial = "other")))
        assertFalse(recovery.matches(plan.copy(user = 1)))
        assertFalse(recovery.matches(plan.copy(items = listOf(item.copy(version = "other")))))
        val copied = mutableListOf<String>()
        events.clear()
        write(
            { part, file, _ ->
                copied.add(part.path)
                Files.write(file, bytes)
            },
            event = events::add,
        )
        assertTrue(interruptedBackups(root).entries.isEmpty())
        assertTrue(runCatching { recoveryChoices(root, recovery) }.isFailure)
        assertEquals(listOf(item.parts.last().path), copied)
        assertTrue(
            events.any {
                it.component == item.parts.first().path && it.status == ExecutionStatus.REUSED
            }
        )
        assertTrue(events.any { it.warning?.contains("Signing certificate") == true })
        assertEquals(ExecutionStatus.VERIFIED, events.last().status)
        assertNull(events.last().component)
    }

    @Test
    fun recoveryBrowserBoundsJournalsAndSupportsOldSelections() = runBlocking {
        val key = plan.stagingKey()
        val folder = Files.createDirectory(root.resolve(".incomplete-$key"))
        val manifest = folder.resolve("journal.json")
        val journal = buildJsonObject {
            put("operation", java.util.UUID.randomUUID().toString())
            put("planSha256", key)
            put("status", "Failed")
            put("payloadCount", 2)
            put("completedThisRun", 0)
        }
        Files.writeString(manifest, journal.toString())
        val old = interruptedBackups(root).entries.single()
        assertTrue(old.matches(plan))
        assertFalse(old.hasSelection)
        Files.write(manifest, ByteArray(256 * 1024 + 1))
        assertEquals(1, interruptedBackups(root).unreadable)
        Files.writeString(manifest, "[".repeat(10000))
        assertEquals(1, interruptedBackups(root).unreadable)
        if (java.io.File.separatorChar == '/') {
            Files.delete(manifest)
            Files.createSymbolicLink(manifest, Files.writeString(root.resolve("outside"), journal.toString()))
            assertEquals(1, interruptedBackups(root).unreadable)
        }
    }

    @Test
    fun emptyDirectoryHasManifestEntryAndNeedsNoTransfer() = runBlocking {
        val folder = Choice("/storage/emulated/10/Documents/empty", "Documents", true)
        val empty = Capture(folder, emptyList(), directories = listOf(folder.id))
        val result =
            DirectoryBackup().write(
                root,
                plan.copy(items = listOf(empty)),
                { _, _, _ -> error("Unexpected transfer") },
                { empty },
            ) {}
        assertTrue(Files.readString(result.directory.resolve("manifest.json")).contains(folder.id))
        assertEquals(listOfNotNull(result.durabilityWarning), result.warnings)
    }

    @Test
    fun corruptionAndChangedSplitListsPreventPublication() = runBlocking {
        val events = mutableListOf<ExecutionEvent>()
        assertTrue(
            runCatching {
                    write({ _, file, _ -> Files.write(file, ByteArray(4)) }, event = events::add)
                }
                .isFailure
        )
        assertEquals(ExecutionStatus.FAILED, events.last().status)
        assertEquals(item.parts.first().path, events.last().component)
        events.clear()
        assertTrue(
            runCatching {
                    write(
                        { _, file, _ -> Files.write(file, bytes) },
                        { item.copy(parts = item.parts.take(1)) },
                        events::add,
                    )
                }
                .isFailure
        )
        assertEquals(ExecutionStatus.FAILED, events.last().status)
        assertNull(events.last().component)
        assertEquals(0, committed())
    }

    @Test
    fun tamperedStagedFileIsTransferredAgain() = runBlocking {
        runCatching { write({ _, file, _ -> Files.write(file, bytes) }, { error("Disconnected") }) }
        val stage = root.toFile().listFiles()!!.single { it.name.startsWith(".incomplete-") }
        stage.resolve("item-0-0.apk").writeBytes(ByteArray(4))
        val copied = mutableListOf<String>()
        write({ part, file, _ ->
            copied.add(part.path)
            Files.write(file, bytes)
        })
        assertEquals(listOf(item.parts.first().path), copied)
    }

    @Test
    fun manifestsAboveStandardLimitRequireOptInAndImportWithoutPreferences() = runBlocking {
        val choice = Choice("/storage/emulated/10/Documents", "Documents", true)
        val prefix = choice.id + "/" + List(18) { "d".repeat(200) }.joinToString("/")
        val capture = Capture(choice, emptyList(), directories = listOf(choice.id) + List(2_400) { "$prefix/$it" })
        val largePlan = plan.copy(items = listOf(capture))
        suspend fun save(allowLarge: Boolean) = DirectoryBackup().write(root,
            largePlan.copy(allowLargeBackups = allowLarge), { _, _, _ -> error("No file selected") }, { capture }, {})

        val failure = runCatching { save(false) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("Allow large backups"))
        assertEquals(0, committed())
        val published = save(true).directory
        val manifest = published.resolve("manifest.json")
        assertTrue(Files.size(manifest) > STANDARD_MANIFEST_BYTES)
        assertEquals(capture.directories.size, importDirectory(published).items.size)

        java.io.RandomAccessFile(manifest.toFile(), "rw").use { it.setLength(MAX_MANIFEST_BYTES + 1L) }
        assertTrue(runCatching { importDirectory(published) }.exceptionOrNull()?.message.orEmpty().contains("32 MiB"))
    }

    @Test
    fun copyFallbackBudgetsNewAndReusedPayloadsAndRecoversAfterInterruption() = runBlocking {
        val folder = Choice("/storage/emulated/10/Documents", "Documents", true)
        val body = ByteArray(8192)
        val sha = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
        val capture = Capture(folder, (0..1).map { Part("${folder.id}/$it", body.size.toLong(), sha) },
            directories = listOf(folder.id))
        var free = 20L * 1024
        val writer = DirectoryBackup(null, { free }, { _, _ -> throw UnsupportedOperationException() })
        val copied = mutableListOf<String>()
        suspend fun save(cancelSecond: Boolean = false) = writer.write(root, plan.copy(items = listOf(capture)),
            { part, file, _ ->
                copied += part.path
                if (cancelSecond && part == capture.parts[1]) throw CancellationException("Interrupted")
                Files.write(file, body)
            }, { capture }, {})

        assertTrue(runCatching { save() }.exceptionOrNull()?.message.orEmpty().contains("Insufficient"))
        assertTrue(copied.isEmpty())
        free = Long.MAX_VALUE
        assertTrue(runCatching { save(cancelSecond = true) }.exceptionOrNull() is CancellationException)
        val cache = root.toFile().listFiles()!!.single { it.name.startsWith(".incomplete-") }.toPath()
        val abandoned = Files.createDirectory(cache.resolve(".publishing-interrupted"))
        Files.write(abandoned.resolve("item-0-0.bin"), body)
        Files.writeString(abandoned.resolve("manifest.json"), "{}")
        assertTrue(runCatching { importDirectory(abandoned) }.exceptionOrNull()?.message.orEmpty().contains("published"))
        copied.clear()
        free = 20L * 1024
        assertTrue(runCatching { save() }.exceptionOrNull()?.message.orEmpty().contains("Insufficient"))
        assertFalse(Files.exists(abandoned))
        assertTrue(copied.isEmpty())
        free = Long.MAX_VALUE
        val result = save()
        assertEquals(listOf(capture.parts.last().path), copied)
        assertEquals(3, importDirectory(result.directory).items.size)
    }

    @Test
    fun fastBackupStillChecksTransferredHashAndWarnsAboutFinalMetadataCheck() = runBlocking {
        val folder = Choice("/storage/emulated/10/Documents", "Documents", true)
        val part = Part("${folder.id}/photo", bytes.size.toLong(), hash, 123)
        val capture = Capture(folder, listOf(part), directories = listOf(folder.id), skippedUnsafePaths = 1)
        var fileInfo = FileInfo(part.path, part.size, part.modifiedSeconds)
        val writer = DirectoryBackup { ItemInfo(listOf(fileInfo), null, null, null, null, capture.directories, 1) }
        val fast = plan.copy(items = listOf(capture), fastBackup = true)
        suspend fun save(payload: ByteArray, selected: BackupPlan = fast, unchecked: Capture = capture) =
            writer.write(root, selected, { _, file, _ -> Files.write(file, payload) }, { unchecked }, {})

        assertTrue(runCatching { save(ByteArray(4)) }.exceptionOrNull()?.message.orEmpty().contains("SHA-256"))
        fileInfo = fileInfo.copy(modifiedSeconds = 124)
        assertTrue(runCatching { save(bytes) }.exceptionOrNull()?.message.orEmpty().contains("Source changed"))
        fileInfo = fileInfo.copy(modifiedSeconds = 123)
        val result = save(bytes)
        assertEquals(2, result.warnings.count { it != result.durabilityWarning })
        val manifest = Files.readString(result.directory.resolve("manifest.json"))
        assertTrue(manifest.contains("metadata-for-eligible-shared-files"))
        assertTrue(manifest.contains("Completed with warnings"))
        assertEquals(2, importDirectory(result.directory).items.size)
        val changed = capture.copy(parts = listOf(part.copy(hash = "0".repeat(64))))
        assertTrue(runCatching { save(bytes, selected = fast.copy(fastBackup = false), unchecked = changed) }.isFailure)
        val missingTime = capture.copy(parts = listOf(part.copy(modifiedSeconds = null)))
        assertTrue(runCatching { save(bytes, selected = fast.copy(items = listOf(missingTime)), unchecked = changed) }.isFailure)
    }

    private inner class RecordingSync : StorageSync {
        override var supportsDirectories = true
        val calls = mutableListOf<String>()
        var failAt: String? = null

        fun record(step: String) {
            calls += step
            if (step == failAt) throw java.io.IOException(step)
        }

        override fun file(path: Path) {
            val name = path.fileName.toString()
            record(when {
                name.startsWith("journal-") -> "journal " + Files.readString(path)
                    .let { Json.parseToJsonElement(it).jsonObject.getValue("status").jsonPrimitive.content }
                    .substringBefore(' ')
                name.startsWith("transfer-") -> "new"
                name == "manifest.json" -> "manifest"
                name.endsWith(".png") -> "thumbnail"
                path.parent.fileName.toString().startsWith(".publishing-") -> "copy"
                else -> "reused"
            })
        }

        override fun directory(path: Path) {
            record(when {
                path == root.toRealPath() -> "root ${committed()}"
                path.fileName.toString().startsWith(".publishing-") -> "output"
                else -> "cache ${committed()}"
            })
        }
    }

    private suspend fun save(sync: RecordingSync) =
        DirectoryBackup(null, { Long.MAX_VALUE }, { _, _ -> throw UnsupportedOperationException() }, sync)
            .write(root, plan, { _, file, _ -> Files.write(file, bytes) }, { item }, {}) {
                if (it.phase == "Snapshot committed") sync.record("success")
            }

    @Test
    fun forcesFilesAndBothParentsBeforeReportingCommit() = runBlocking {
        val sync = RecordingSync()
        save(sync)
        assertEquals(listOf(
            "root 0", "journal In", "cache 0", "new", "copy", "new", "copy", "manifest",
            "output", "cache 0", "root 1", "cache 1", "journal Committed", "cache 1", "success",
        ), sync.calls)
    }

    @Test
    fun failedBarriersPreventCommitAndRetryForcesReusedFiles() = runBlocking {
        val sync = RecordingSync()
        for (point in listOf("journal In", "new", "copy", "manifest", "output", "reused")) {
            sync.failAt = point
            assertEquals(point, runCatching { save(sync) }.exceptionOrNull()?.message)
            assertEquals(0, committed())
            assertFalse("success" in sync.calls)
        }
        sync.calls.clear()
        sync.failAt = null
        save(sync)
        assertEquals(2, sync.calls.count { it == "reused" })
        assertFalse("new" in sync.calls)
    }

    @Test
    fun failureAfterRenameKeepsPublishedBytesAndRecoveryFilesWithoutSuccess() = runBlocking {
        for ((index, point) in listOf("root 1", "cache 2", "journal Committed").withIndex()) {
            val sync = RecordingSync().apply { failAt = point }
            val failure = runCatching { save(sync) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("was published"))
            assertFalse("success" in sync.calls)
            assertEquals(index + 1, committed())
            val cache = tmp.root.listFiles()!!.single { it.name.startsWith(".incomplete") }
            assertTrue(cache.resolve("journal.json").readText().contains("unconfirmed"))
            assertArrayEquals(bytes, cache.resolve("item-0-0.apk").readBytes())
        }
        for (snapshot in tmp.root.listFiles()!!.filter { it.name.startsWith("backup-") })
            assertEquals(2, importDirectory(snapshot.toPath()).items.single().parts.size)
    }

    @Test
    fun unavailableDirectorySyncIsReported() = runBlocking {
        val saved = save(RecordingSync().apply { supportsDirectories = false })
        assertTrue(saved.durabilityWarning in saved.warnings)
        assertTrue(Files.readString(saved.directory.resolve("manifest.json")).contains("Power-loss"))
    }

    private fun thumbnail(width: Int = 32): ByteArray {
        val image = java.awt.image.BufferedImage(width, 32, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        return java.io.ByteArrayOutputStream().use {
            javax.imageio.ImageIO.write(image, "png", it)
            it.toByteArray()
        }
    }

    @Test
    fun thumbnailSyncFailureOmitsPreviewAndCommitsVerifiedPayload() = runBlocking {
        val sync = RecordingSync().apply { failAt = "thumbnail" }
        val writer = DirectoryBackup(null, { Long.MAX_VALUE }, { _, _ -> throw UnsupportedOperationException() },
            sync, previews = { _, _ -> AppPreview("Notes", thumbnail()) })
        val saved = writer.write(root, plan, { _, file, _ -> Files.write(file, bytes) }, { item }, {})
        assertTrue(saved.warnings.any { "preview" in it })
        assertFalse(Files.exists(saved.directory.resolve("icon-0.png")))
        assertNull(importDirectory(saved.directory).items.single().preview)
    }

    @Test
    fun damagedPreviewsAreDiscardedWithoutWeakeningPayloadChecks() = runBlocking {
        val png = thumbnail()
        val directory = DirectoryBackup(previews = { _, _ -> AppPreview("Notes", png) })
            .write(root, plan, { _, file, _ -> Files.write(file, bytes) }, { item }, {}).directory
        val manifest = directory.resolve("manifest.json")
        val original = Files.readString(manifest)
        val icon = directory.resolve("icon-0.png")
        assertFalse(original.substringAfter("\"thumbnail\":{").substringBefore("}").contains("sha256"))
        Files.writeString(manifest, original.replace("\"thumbnail\":{", "\"thumbnail\":{\"sha256\":\"ignored\","))
        assertArrayEquals(png, importDirectory(directory).items.single().preview?.png)
        suspend fun assertDiscarded() {
            val snapshot = importDirectory(directory)
            assertEquals(1, snapshot.discardedPreviews)
            assertNull(snapshot.items.single().preview)
            assertEquals(item.parts, snapshot.items.single().parts.map { it.part })
        }
        for (changed in listOf(
            original.replace("icon-0.png", "../outside.png"),
            original.replace("Notes", "n".repeat(161)),
            original.replace("Notes", "one\\ntwo"),
            original.replace("\"size\":${png.size}", "\"size\":16385"),
        )) {
            assertNotEquals(original, changed)
            Files.writeString(manifest, changed)
            assertDiscarded()
        }
        Files.writeString(manifest, original)
        Files.write(icon, png.copyOf().also { it[29] = (it[29].toInt() xor 1).toByte() })
        assertDiscarded()
        Files.delete(icon)
        assertDiscarded()
        if (java.io.File.separatorChar == '/') {
            Files.createSymbolicLink(icon, Files.write(root.resolve("outside.png"), png))
            assertDiscarded()
        }
        Files.write(directory.resolve("item-0-0.apk"), ByteArray(4))
        assertTrue(runCatching { importDirectory(directory) }.isFailure)
        assertThrows(IllegalArgumentException::class.java) { AppPreview(null, thumbnail(49)) }
        assertThrows(IllegalArgumentException::class.java) { AppPreview(null, ByteArray(16385)) }
        Unit
    }

    @Test
    fun optionalLabelsAndLegacyManifestsKeepTheOriginalApkIdentity() = runBlocking {
        for (label in listOf(null, "A different name")) {
            val result = DirectoryBackup(previews = { _, _ -> label?.let { AppPreview(it, null) } })
                .write(root, plan, { _, file, _ -> Files.write(file, bytes) }, { item }, {})
            val app = importDirectory(result.directory).items.single()
            assertEquals(item.choice.id, app.id)
            assertEquals(label, app.preview?.label)
            assertNull(app.preview?.png)
            assertFalse(Files.exists(result.directory.resolve("icon-0.png")))
            assertEquals(item.parts, app.parts.map { it.part })
        }
    }
}
