package local.androidbackup.backup

import com.android.apksig.ApkVerifier
import java.nio.channels.FileChannel
import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

data class BackupPlan(
    val serial: String,
    val user: Int,
    val device: Map<String, String?>,
    val items: List<Capture>,
)

data class TransferStatus(
    val phase: String,
    val item: String,
    val bytes: Long,
    val total: Long,
    val completed: Int,
    val count: Int,
    val elapsedSeconds: Long,
    val speed: Long? = null,
    val itemEtaSeconds: Long? = null,
    val itemBytes: Long? = null,
    val itemSize: Long? = null,
)

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

internal suspend fun verified(file: Path, part: Part): Boolean {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != part.size)
        return false
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.hex() == part.hash
}

private fun BackupPlan.content() = buildJsonObject {
    put("formatVersion", 1)
    put("compression", "none")
    put("encryption", "none")
    put("user", user)
    put("device", buildJsonObject { device.forEach { (k, v) -> put(k, v) } })
    put("provider", "authorized-adb")
    put(
        "items",
        buildJsonArray {
            items.forEachIndexed { i, capture ->
                add(
                    buildJsonObject {
                        put("category", capture.choice.category)
                        put("directories", JsonArray(capture.directories.map(::JsonPrimitive)))
                        put("source", capture.choice.id)
                        put("versionCode", capture.version)
                        put("versionName", capture.versionName)
                        put("primaryAbi", capture.primaryAbi)
                        put(
                            "splitNames",
                            capture.splitNames?.let { names ->
                                JsonArray(names.map(::JsonPrimitive))
                            } ?: JsonNull,
                        )
                        put("privateData", "not selected")
                        put(
                            "parts",
                            buildJsonArray {
                                capture.parts.forEachIndexed { j, p ->
                                    add(
                                        buildJsonObject {
                                            put("originalPath", p.path)
                                            put("file", objectName(i, j, capture))
                                            put("size", p.size)
                                            put("modifiedSeconds", p.modifiedSeconds)
                                            put("sha256", p.hash)
                                        }
                                    )
                                }
                            },
                        )
                    }
                )
            }
        },
    )
}

private fun objectName(i: Int, j: Int, c: Capture) =
    "item-$i-$j" + if (c.choice.category.endsWith("apps")) ".apk" else ".bin"

data class BackupResult(val directory: Path, val warnings: List<String>)

internal fun signingCertificates(file: Path): List<String> =
    try {
        val verification = ApkVerifier.Builder(file.toFile()).build().verify()
        if (verification.isVerified)
            verification.signerCertificates
                .map { cert ->
                    MessageDigest.getInstance("SHA-256").apply { update(cert.encoded) }.hex()
                }
                .sorted()
        else emptyList()
    } catch (_: java.security.GeneralSecurityException) {
        emptyList()
    } catch (_: com.android.apksig.apk.ApkFormatException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: IllegalStateException) {
        emptyList()
    }

class DirectoryBackup {
    suspend fun write(
        destination: Path,
        plan: BackupPlan,
        copy: suspend (Part, Path, (Long) -> Unit) -> Unit,
        recheck: suspend (Choice) -> Capture,
        progress: (TransferStatus) -> Unit,
    ): BackupResult =
        withContext(Dispatchers.IO) {
            require(
                plan.items.isNotEmpty() &&
                    plan.items.all { it.parts.isNotEmpty() || it.directories.isNotEmpty() }
            )
            val root = destination.toRealPath()
            require(Files.isDirectory(root))
            val content = plan.content()
            val key =
                MessageDigest.getInstance("SHA-256")
                    .apply {
                        update(plan.serial.toByteArray())
                        update(0)
                        update(JsonObject(content - "device").toString().toByteArray())
                        update(0)
                        update(plan.device["Build fingerprint"].orEmpty().toByteArray())
                    }
                    .hex()
            val cache = root.resolve(".incomplete-$key")
            try {
                Files.createDirectory(cache)
            } catch (_: FileAlreadyExistsException) {
                require(Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) {
                    "Unsafe staging directory."
                }
            }
            val total =
                plan.items.flatMap { it.parts }.fold(0L) { sum, p -> Math.addExact(sum, p.size) }
            val warnings = mutableListOf<String>()
            val signatures = mutableMapOf<String, JsonElement>()
            val id = UUID.randomUUID().toString()
            val snapshot = root.resolve("backup-$id")
            val lockFile = cache.resolve("lock")
            FileChannel.open(
                    lockFile,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                )
                .use { channel ->
                    val lock = channel.tryLock() ?: error("Another backup owns this plan.")
                    lock.use {
                        val entries = linkedMapOf<String, String>()
                        val journal = cache.resolve("journal.json")
                        fun checkpoint(state: String) {
                            val file = Files.createTempFile(cache, "journal-", ".tmp")
                            try {
                                Files.writeString(
                                    file,
                                    buildJsonObject {
                                            put("operation", id)
                                            put("status", state)
                                            put(
                                                "items",
                                                buildJsonObject {
                                                    entries.forEach { (name, status) ->
                                                        put(name, status)
                                                    }
                                                },
                                            )
                                        }
                                        .toString(),
                                )
                                Files.move(
                                    file,
                                    journal,
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING,
                                )
                            } finally {
                                Files.deleteIfExists(file)
                            }
                        }
                        plan.items.flatMap { it.parts }.forEach { entries[it.path] = "Pending" }
                        checkpoint("In progress")
                        val output = Files.createTempDirectory(root, ".publishing-")
                        val created = mutableListOf<Path>()
                        var done = 0L
                        var completed = 0
                        val count = plan.items.sumOf { it.parts.size }
                        val started = System.nanoTime()
                        fun report(
                            phase: String,
                            item: String,
                            bytes: Long,
                            speed: Long? = null,
                            eta: Long? = null,
                            itemBytes: Long? = null,
                            itemSize: Long? = null,
                        ) {
                            progress(
                                TransferStatus(
                                    phase,
                                    item,
                                    bytes,
                                    total,
                                    completed,
                                    count,
                                    (System.nanoTime() - started) / 1_000_000_000,
                                    speed,
                                    eta,
                                    itemBytes,
                                    itemSize,
                                )
                            )
                        }
                        try {
                            var needed = 0L
                            for ((i, c) in plan.items.withIndex()) for ((j, p) in
                                c.parts.withIndex()) {
                                if (
                                    !Files.isRegularFile(
                                        cache.resolve(objectName(i, j, c)),
                                        LinkOption.NOFOLLOW_LINKS,
                                    )
                                )
                                    needed = Math.addExact(needed, p.size)
                            }
                            require(Files.getFileStore(root).usableSpace >= needed) {
                                "Insufficient space for the selected files."
                            }
                            for ((i, c) in plan.items.withIndex()) {
                                val packageSigners = mutableSetOf<List<String>>()
                                for ((j, p) in c.parts.withIndex()) {
                                    val name = objectName(i, j, c)
                                    val saved = cache.resolve(name)
                                    entries[p.path] = "Checking staged content"
                                    checkpoint("In progress")
                                    report("Checking staged file", p.path, done)
                                    if (!verified(saved, p)) {
                                        require(Files.getFileStore(root).usableSpace >= p.size) {
                                            "Insufficient destination space."
                                        }
                                        val tmp = Files.createTempFile(cache, "transfer-", ".tmp")
                                        try {
                                            val transferStart = System.nanoTime()
                                            copy(p, tmp) { n ->
                                                val seconds =
                                                    (System.nanoTime() - transferStart) / 1e9
                                                val rate =
                                                    if (seconds >= 0.25)
                                                        (n / seconds).toLong().takeIf { it > 0 }
                                                    else null
                                                report(
                                                    "Transferring",
                                                    p.path,
                                                    done + n,
                                                    rate,
                                                    rate?.let { (p.size - n) / it },
                                                    n, p.size,
                                                )
                                            }
                                            report("Verifying transfer", p.path, done + p.size)
                                            require(verified(tmp, p)) {
                                                "Size or SHA-256 mismatch for ${p.path}"
                                            }
                                            Files.move(
                                                tmp,
                                                saved,
                                                StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        } finally {
                                            Files.deleteIfExists(tmp)
                                        }
                                    }
                                    val file = output.resolve(name)
                                    created.add(file)
                                    try {
                                        Files.createLink(file, saved)
                                    } catch (_: java.io.IOException) {
                                        Files.copy(saved, file)
                                    } catch (_: UnsupportedOperationException) {
                                        Files.copy(saved, file)
                                    }
                                    report("Verifying snapshot", p.path, done + p.size)
                                    require(verified(file, p)) {
                                        "Final verification failed for ${p.path}"
                                    }
                                    if (c.choice.category.endsWith("apps")) {
                                        val fingerprints = signingCertificates(file)
                                        signatures[name] =
                                            JsonArray(fingerprints.map(::JsonPrimitive))
                                        if (fingerprints.isEmpty())
                                            warnings +=
                                                "Signing certificate unverified for ${p.path}"
                                        else packageSigners.add(fingerprints)
                                    }
                                    done += p.size
                                    completed++
                                    entries[p.path] = "Verified"
                                    checkpoint("In progress")
                                }
                                require(packageSigners.size <= 1) {
                                    "APK components have different signing certificates."
                                }
                            }
                            for (item in plan.items) {
                                report("Rechecking source", item.choice.id, done)
                                require(recheck(item.choice) == item) {
                                    "Source changed. Review a fresh plan."
                                }
                            }
                            val manifest =
                                JsonObject(
                                    content +
                                        mapOf(
                                            "backupId" to JsonPrimitive(id),
                                            "createdAt" to JsonPrimitive(Instant.now().toString()),
                                            "signerCertificateSha256" to JsonObject(signatures),
                                            "warnings" to JsonArray(warnings.map(::JsonPrimitive)),
                                            "result" to
                                                JsonPrimitive(
                                                    if (warnings.isEmpty()) "Completed and verified"
                                                    else "Completed with warnings"
                                                ),
                                        )
                                )
                            val file = output.resolve("manifest.json")
                            created.add(file)
                            Files.writeString(
                                file,
                                manifest.toString(),
                                StandardOpenOption.CREATE_NEW,
                            )
                            currentCoroutineContext().ensureActive()
                            Files.move(output, snapshot, StandardCopyOption.ATOMIC_MOVE)
                            runCatching { checkpoint("Committed $id") }
                        } catch (failure: Exception) {
                            val status =
                                if (failure is CancellationException) "Cancelled" else "Failed"
                            runCatching { checkpoint(status) }
                                .exceptionOrNull()
                                ?.let(failure::addSuppressed)
                            throw failure
                        } finally {
                            if (Files.exists(output)) {
                                created.forEach { Files.deleteIfExists(it) }
                                Files.deleteIfExists(output)
                            }
                        }
                        // Remove only the reviewed objects. Keep the lock inode stable for
                        // concurrent retries.
                        plan.items.forEachIndexed { i, c ->
                            c.parts.indices.forEach { j ->
                                runCatching {
                                    Files.deleteIfExists(cache.resolve(objectName(i, j, c)))
                                }
                            }
                        }
                    }
                }
            BackupResult(snapshot, warnings)
        }
}
