package local.androidbackup.backup

import com.android.apksig.ApkVerifier
import java.nio.channels.FileChannel
import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.androidbackup.core.ExecutionEvent
import local.androidbackup.core.ExecutionStatus

data class BackupPlan(
    val serial: String,
    val user: Int,
    val device: Map<String, String?>,
    val items: List<Capture>,
    val allowLargeBackups: Boolean = false,
    val fastBackup: Boolean = false,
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

private fun MessageDigest.hex() = java.util.HexFormat.of().formatHex(digest())

internal suspend fun verified(file: Path, part: Part): Boolean {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != part.size)
        return false
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(part.size.coerceIn(1, 65536).toInt())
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

internal fun BackupPlan.stagingKey(content: JsonObject = content()): String =
    MessageDigest.getInstance("SHA-256")
        .apply {
            update(serial.toByteArray())
            update(0)
            update(JsonObject(content - "device").toString().toByteArray())
            update(0)
            update(device["Build fingerprint"].orEmpty().toByteArray())
        }
        .hex()

private fun objectName(i: Int, j: Int, c: Capture) =
    "item-$i-$j" + if (c.choice.category.endsWith("apps")) ".apk" else ".bin"

data class BackupResult(val directory: Path, val warnings: List<String>, val durabilityWarning: String? = null)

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

private fun Capture.canRecheckMetadata() = !choice.category.endsWith("apps") &&
    parts.isNotEmpty() && parts.all { it.modifiedSeconds != null }

private fun Capture.matchesMetadata(info: ItemInfo) =
    parts.map { FileInfo(it.path, it.size, it.modifiedSeconds) } == info.files &&
        directories == info.directories && skippedUnsafePaths == info.skippedUnsafePaths

class DirectoryBackup internal constructor(
    private val describeForFastRecheck: (suspend (Choice) -> ItemInfo)?,
    private val usableSpace: (Path) -> Long,
    private val link: (Path, Path) -> Unit,
    private val sync: StorageSync = HostSync,
    private val previews: (suspend (Capture, Path) -> AppPreview?)? = null,
) {
    constructor(describeForFastRecheck: (suspend (Choice) -> ItemInfo)? = null) : this(
        describeForFastRecheck, { Files.getFileStore(it).usableSpace }, { file, saved -> Files.createLink(file, saved) },
    )

    constructor(
        previews: suspend (Capture, Path) -> AppPreview?,
        describeForFastRecheck: (suspend (Choice) -> ItemInfo)? = null,
    ) : this(
        describeForFastRecheck, { Files.getFileStore(it).usableSpace }, { file, saved -> Files.createLink(file, saved) },
        previews = previews,
    )

    private fun tryLink(file: Path, saved: Path) = try {
        link(file, saved)
        true
    } catch (_: java.io.IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    }

    private fun supportsLinks(cache: Path, output: Path): Boolean {
        val source = Files.createTempFile(cache, "link-probe-", ".tmp")
        val target = output.resolve("link-probe")
        try {
            return tryLink(target, source)
        } finally {
            Files.deleteIfExists(target)
            Files.deleteIfExists(source)
        }
    }

    private fun clearInterruptedPublication(cache: Path, payloadNames: Set<String>) {
        Files.newDirectoryStream(cache, ".publishing-*").use { directories ->
            for (directory in directories) {
                require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Unsafe publication staging path." }
                Files.newDirectoryStream(directory).use { files ->
                    for (file in files) {
                        val name = file.fileName.toString()
                        require((name in payloadNames || name == "manifest.json" || name == "link-probe") &&
                            Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "Unexpected publication staging file." }
                        Files.delete(file)
                    }
                }
                Files.delete(directory)
            }
        }
        Files.newDirectoryStream(cache, "*.tmp").use { files ->
            val temporaryName = Regex("(?:transfer|journal|link-probe)-[0-9]+\\.tmp")
            for (file in files) if (temporaryName.matches(file.fileName.toString()) &&
                Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) Files.delete(file)
        }
    }

    suspend fun write(
        destination: Path,
        plan: BackupPlan,
        copy: suspend (Part, Path, (Long) -> Unit) -> Unit,
        recheck: suspend (Choice) -> Capture,
        progress: (TransferStatus) -> Unit,
    ): BackupResult = write(destination, plan, copy, recheck, progress, {})

    suspend fun write(
        destination: Path,
        plan: BackupPlan,
        copy: suspend (Part, Path, (Long) -> Unit) -> Unit,
        recheck: suspend (Choice) -> Capture,
        progress: (TransferStatus) -> Unit,
        event: (ExecutionEvent) -> Unit,
    ): BackupResult =
        withContext(Dispatchers.IO) {
            require(
                plan.items.isNotEmpty() &&
                    plan.items.all { it.parts.isNotEmpty() || it.directories.isNotEmpty() }
            )
            checkVolumeDestinations(plan.items)
            val root = destination.toRealPath()
            require(Files.isDirectory(root))
            val content = plan.content()
            val manifestLimit = if (plan.allowLargeBackups) MAX_MANIFEST_BYTES else STANDARD_MANIFEST_BYTES
            fun manifestBytes(json: JsonObject): ByteArray = json.toString().encodeToByteArray().also {
                require(it.size <= manifestLimit) {
                    if (plan.allowLargeBackups) "Backup manifest exceeds 32 MiB. Select fewer items."
                    else "Backup manifest exceeds 8 MiB. Enable Allow large backups or select fewer items."
                }
            }
            val minimumManifestBytes = manifestBytes(content).size.toLong()
            val key = plan.stagingKey(content)
            val selection = plan.recoverySelection()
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
            val durabilityWarning = if (sync.supportsDirectories) null
                else "Directory synchronization is unavailable. Power-loss durability cannot be confirmed."
            durabilityWarning?.let(warnings::add)
            for (item in plan.items) if (item.skippedUnsafePaths > 0)
                warnings += "Skipped ${item.skippedUnsafePaths} unsupported path(s) in ${item.choice.id}."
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
                        val payloadNames = plan.items.flatMapIndexed { i, capture ->
                            capture.parts.indices.map { j -> objectName(i, j, capture) }
                        }.toSet()
                        val thumbnails = plan.items.mapIndexedNotNull { i, item ->
                            if (item.choice.category.endsWith("apps")) thumbnailName(i) else null
                        }
                        clearInterruptedPublication(cache, payloadNames + thumbnails)
                        val count = plan.items.sumOf { it.parts.size }
                        var completed = 0
                        val journal = cache.resolve("journal.json")
                        fun checkpoint(state: String) {
                            val file = Files.createTempFile(cache, "journal-", ".tmp")
                            try {
                                Files.writeString(
                                    file,
                                    buildJsonObject {
                                            put("operation", id)
                                            put("status", state)
                                            put("planSha256", key)
                                            put("payloadCount", count)
                                            if (selection != null && !state.startsWith("Committed")) put("selection", selection)
                                            put("completedThisRun", completed)
                                        }
                                        .toString(),
                                )
                                sync.file(file)
                                Files.move(
                                    file,
                                    journal,
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING,
                                )
                                sync.directory(cache)
                            } finally {
                                Files.deleteIfExists(file)
                            }
                        }
                        sync.directory(root)
                        checkpoint("In progress")
                        val output = Files.createTempDirectory(cache, ".publishing-")
                        val created = mutableListOf<Path>()
                        var done = 0L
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
                        var published = false
                        var currentItem: String? = null
                        var currentPart: String? = null
                        try {
                            val useLinks = supportsLinks(cache, output)
                            var needed = Math.addExact(minimumManifestBytes, if (useLinks) 0 else total)
                            val reusable = mutableSetOf<String>()
                            for ((i, c) in plan.items.withIndex()) for ((j, p) in
                                c.parts.withIndex()) {
                                currentCoroutineContext().ensureActive()
                                val name = objectName(i, j, c)
                                val saved = cache.resolve(name)
                                if (Files.isRegularFile(saved, LinkOption.NOFOLLOW_LINKS))
                                    report("Checking staged file", p.path, 0)
                                if (verified(saved, p)) reusable += name
                                else needed = Math.addExact(needed, p.size)
                            }
                            require(usableSpace(root) >= needed) {
                                "Insufficient destination space. Backup staging requires at least $needed bytes."
                            }
                            val collected = mutableMapOf<Int, AppPreview>()
                            var thumbnailBudget = MAX_THUMBNAILS
                            var previewMissing = false
                            for ((i, c) in plan.items.withIndex()) {
                                currentItem = c.choice.id
                                val packageSigners = mutableSetOf<List<String>>()
                                for ((j, p) in c.parts.withIndex()) {
                                    currentPart = p.path
                                    fun milestone(
                                        status: ExecutionStatus,
                                        phase: String,
                                        warning: String? = null,
                                    ) =
                                        event(
                                            ExecutionEvent(
                                                c.choice.id,
                                                status,
                                                phase,
                                                p.path,
                                                warning = warning,
                                            )
                                        )
                                    val name = objectName(i, j, c)
                                    val saved = cache.resolve(name)
                                    report("Checking staged file", p.path, done)
                                    milestone(ExecutionStatus.VERIFYING, "Checking staged file")
                                    val reused = name in reusable
                                    if (!reused) {
                                        milestone(ExecutionStatus.TRANSFERRING, "Starting transfer")
                                        require(usableSpace(root) >= p.size) {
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
                                                event(
                                                    ExecutionEvent(
                                                        c.choice.id,
                                                        ExecutionStatus.TRANSFERRING,
                                                        "Transferring",
                                                        p.path,
                                                        n,
                                                        p.size,
                                                    )
                                                )
                                                report(
                                                    "Transferring",
                                                    p.path,
                                                    done + n,
                                                    rate,
                                                    rate?.let { (p.size - n) / it },
                                                    n,
                                                    p.size,
                                                )
                                            }
                                            report("Verifying transfer", p.path, done + p.size)
                                            milestone(
                                                ExecutionStatus.VERIFYING,
                                                "Verifying transfer",
                                            )
                                            require(verified(tmp, p)) {
                                                "Size or SHA-256 mismatch for ${p.path}"
                                            }
                                            sync.file(tmp)
                                            // The verified file itself is the per-payload recovery checkpoint.
                                            Files.move(
                                                tmp,
                                                saved,
                                                StandardCopyOption.ATOMIC_MOVE,
                                                StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        } finally {
                                            Files.deleteIfExists(tmp)
                                        }
                                    }
                                    if (reused) {
                                        sync.file(saved)
                                        milestone(
                                            ExecutionStatus.REUSED,
                                            "Reusing verified staged file",
                                        )
                                    }
                                    val file = output.resolve(name)
                                    created.add(file)
                                    val linked = useLinks && tryLink(file, saved)
                                    if (!linked) {
                                        require(usableSpace(root) >= p.size) {
                                            "Insufficient destination space for a snapshot copy."
                                        }
                                        Files.copy(saved, file, LinkOption.NOFOLLOW_LINKS)
                                    }
                                    report("Verifying snapshot", p.path, done + p.size)
                                    milestone(ExecutionStatus.VERIFYING, "Verifying snapshot")
                                    require(verified(file, p)) {
                                        "Final verification failed for ${p.path}"
                                    }
                                    // A hard link shares the already forced staging inode.
                                    if (!linked) sync.file(file)
                                    if (c.choice.category.endsWith("apps")) {
                                        val fingerprints = signingCertificates(file)
                                        signatures[name] =
                                            JsonArray(fingerprints.map(::JsonPrimitive))
                                        if (fingerprints.isEmpty()) {
                                            val warning = "Signing certificate unverified"
                                            warnings += "$warning for ${p.path}"
                                            milestone(
                                                ExecutionStatus.VERIFYING,
                                                "Checking APK signature",
                                                warning,
                                            )
                                        } else packageSigners.add(fingerprints)
                                    }
                                    done += p.size
                                    completed++
                                    milestone(
                                        if (reused) ExecutionStatus.REUSED
                                        else ExecutionStatus.VERIFIED,
                                        "Snapshot copy verified",
                                    )
                                }
                                currentPart = null
                                require(packageSigners.size <= 1) {
                                    "APK components have different signing certificates."
                                }
                                if (previews != null && c.choice.category.endsWith("apps")) {
                                    val base = c.parts.indexOfFirst { it.path.endsWith("/base.apk") }
                                        .takeIf { it >= 0 } ?: if (c.parts.size == 1) 0 else continue
                                    val preview = try {
                                        previews(c, output.resolve(objectName(i, base, c)))
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        null // Presentation failures cannot invalidate a verified APK set.
                                    }
                                    if (preview == null) {
                                        previewMissing = true
                                        continue
                                    }
                                    val size = preview.png?.size ?: 0
                                    if (size <= thumbnailBudget) {
                                        collected[i] = preview
                                        thumbnailBudget -= size
                                    } else {
                                        previewMissing = true
                                        if (preview.label != null) collected[i] = AppPreview(preview.label, null)
                                    }
                                }
                            }
                            var metadataRechecks = 0
                            val describe = describeForFastRecheck
                            for (item in plan.items) {
                                currentItem = item.choice.id
                                val useMetadata = plan.fastBackup && describe != null && item.canRecheckMetadata()
                                event(
                                    ExecutionEvent(
                                        item.choice.id,
                                        ExecutionStatus.VERIFYING,
                                        if (useMetadata) "Rechecking source metadata" else "Rechecking source",
                                        warning = if (item.skippedUnsafePaths > 0)
                                            "Skipped ${item.skippedUnsafePaths} unsupported path(s)." else null,
                                    )
                                )
                                report("Rechecking source", item.choice.id, done)
                                val unchanged = if (useMetadata) {
                                    metadataRechecks++
                                    item.matchesMetadata(checkNotNull(describe)(item.choice))
                                } else recheck(item.choice) == item
                                require(unchanged) {
                                    "Source changed. Review a fresh plan."
                                }
                            }
                            currentItem = null
                            if (metadataRechecks > 0)
                                warnings += "Fast backup used size and modification time for the final source recheck. Changes with the same size and timestamp may go undetected."
                            val manifest =
                                JsonObject(
                                    content +
                                        mapOf(
                                            "backupId" to JsonPrimitive(id),
                                            "createdAt" to JsonPrimitive(Instant.now().toString()),
                                            "signerCertificateSha256" to JsonObject(signatures),
                                            "sourceRecheck" to JsonPrimitive(
                                                if (metadataRechecks > 0) "metadata-for-eligible-shared-files"
                                                else "sha256"
                                            ),
                                            "warnings" to JsonArray(warnings.map(::JsonPrimitive)),
                                            "result" to
                                                JsonPrimitive(
                                                    if (warnings.isEmpty()) "Completed and verified"
                                                    else "Completed with warnings"
                                                ),
                                        )
                                )
                            var finalManifest = if (collected.isEmpty()) manifest else addPreviews(
                                manifest, manifestLimit - manifestBytes(manifest).size - 128,
                                collected, output, created, sync,
                            ) { previewMissing = true }
                            if (previewMissing) {
                                warnings += "Some optional app previews were omitted."
                                // A nearly full payload-only manifest may have no space for a warning.
                                if (manifestBytes(finalManifest).size <= manifestLimit - 128) {
                                    finalManifest = JsonObject(finalManifest + mapOf(
                                        "warnings" to JsonArray(warnings.map(::JsonPrimitive)),
                                        "result" to JsonPrimitive("Completed with warnings"),
                                    ))
                                }
                            }
                            val file = output.resolve("manifest.json")
                            created.add(file)
                            Files.write(
                                file,
                                manifestBytes(finalManifest),
                                StandardOpenOption.CREATE_NEW,
                            )
                            sync.file(file)
                            sync.directory(output)
                            // Batch staging entries instead of forcing the directory per component.
                            sync.directory(cache)
                            currentCoroutineContext().ensureActive()
                            Files.move(output, snapshot, StandardCopyOption.ATOMIC_MOVE)
                            published = true
                            sync.directory(root)
                            sync.directory(cache)
                            checkpoint("Committed $id")
                            plan.items.forEach { item ->
                                event(
                                    ExecutionEvent(
                                        item.choice.id,
                                        ExecutionStatus.VERIFIED,
                                        "Snapshot committed",
                                        warning = if (plan.fastBackup && describe != null && item.canRecheckMetadata())
                                            "Final recheck used size and modification time. Same-size changes with the same timestamp may go undetected."
                                        else null,
                                    )
                                )
                            }
                        } catch (failure: Exception) {
                            val status =
                                if (failure is CancellationException) "Cancelled" else "Failed"
                            currentItem?.let {
                                event(
                                    ExecutionEvent(
                                        it,
                                        if (failure is CancellationException)
                                            ExecutionStatus.CANCELLED
                                        else ExecutionStatus.FAILED,
                                        status,
                                        currentPart,
                                    )
                                )
                            }
                            val state = if (published) "Published $id, completion unconfirmed" else status
                            runCatching { checkpoint(state) }
                                .exceptionOrNull()
                                ?.let(failure::addSuppressed)
                            if (published)
                                throw java.io.IOException(
                                    "Snapshot $snapshot was published but completion could not be confirmed. " +
                                        "Verify it before use. ${failure.message}", failure
                                )
                            throw failure
                        } finally {
                            if (Files.exists(output)) {
                                created.forEach { Files.deleteIfExists(it) }
                                Files.deleteIfExists(output)
                            }
                        }
                        // Remove only the reviewed objects. Keep the lock inode stable for
                        // concurrent retries.
                        for (name in payloadNames) runCatching { Files.deleteIfExists(cache.resolve(name)) }
                    }
                }
            BackupResult(snapshot, warnings, durabilityWarning)
        }
}
