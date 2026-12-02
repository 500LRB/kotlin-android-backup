package local.androidbackup.backup

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus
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
        val copied = mutableListOf<String>()
        events.clear()
        write(
            { part, file, _ ->
                copied.add(part.path)
                Files.write(file, bytes)
            },
            event = events::add,
        )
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
        assertTrue(result.warnings.isEmpty())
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
}
