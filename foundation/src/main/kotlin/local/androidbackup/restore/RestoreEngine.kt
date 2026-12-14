package local.androidbackup.restore

import com.android.apksig.apk.ApkUtils
import com.android.apksig.internal.apk.AndroidBinXmlParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import local.androidbackup.adb.*
import local.androidbackup.backup.*
import local.androidbackup.core.*
import local.androidbackup.device.resolveDevicePath

enum class Decision(val label: String) {
    RESTORE("Restore"),
    SKIP("Skip"),
    REPLACE("Replace"),
    BOTH("Keep both"),
}

data class Assessment(
    val item: RestoreItem,
    val reason: String,
    val options: List<Decision>,
    val observed: String = "",
    val interactiveMove: Boolean = false,
    val hostReadback: Boolean = false,
)

data class RestoreProgress(
    val phase: String,
    val item: String,
    val completed: Int,
    val total: Int,
    val bytes: Long? = null,
    val size: Long? = null,
    val bytesPerSecond: Long? = null,
)

data class ItemResult(val item: String, val outcome: String, val warning: String? = null)

fun restoreStagingBytes(review: List<Assessment>, choices: Map<String, Decision>): Long {
    var bytes = 0L
    for (row in review) {
        val decision = choices.getValue(row.item.id)
        require(decision in row.options)
        if (decision == Decision.SKIP) continue
        for (payload in row.item.parts) {
            require(payload.part.size >= 0)
            bytes = Math.addExact(bytes, payload.part.size)
        }
    }
    return bytes
}

private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

private fun blocked(item: RestoreItem, reason: String) =
    Assessment(item, reason, listOf(Decision.SKIP))

private data class ApkIdentity(
    val version: Long,
    val minSdk: Int,
    val split: String,
    val signers: List<String>,
)

private fun identity(payload: Payload, expectedPackage: String): ApkIdentity {
    val data =
        ZipFile(payload.file.toFile()).use { zip ->
            var expanded = 0L
            require(zip.size() <= 100_000) { "Too many APK entries." }
            for (member in zip.entries()) {
                require(member.size >= 0)
                expanded = Math.addExact(expanded, member.size)
                require(expanded <= 4L * 1024 * 1024 * 1024) {
                    "APK contents exceed inspection limits."
                }
            }
            val entry =
                requireNotNull(zip.getEntry("AndroidManifest.xml")) { "Missing APK manifest." }
            require(entry.size in 1..4_194_304)
            zip.getInputStream(entry)
                .use { it.readNBytes(4_194_305) }
                .also { require(it.size.toLong() == entry.size) }
        }
    fun manifest() = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    require(ApkUtils.getPackageNameFromBinaryAndroidManifest(manifest()) == expectedPackage) {
        "APK package differs from backup."
    }
    val xml = AndroidBinXmlParser(manifest())
    require(xml.next() == AndroidBinXmlParser.EVENT_START_ELEMENT && xml.name == "manifest")
    val splitIndex =
        (0 until xml.attributeCount).firstOrNull {
            xml.getAttributeName(it) == "split" && xml.getAttributeNamespace(it).isEmpty()
        }
    val signers = signingCertificates(payload.file)
    require(signers.isNotEmpty() && signers == payload.signers.sorted()) {
        "APK signature is missing, invalid or differs from backup."
    }
    return ApkIdentity(
        ApkUtils.getLongVersionCodeFromBinaryAndroidManifest(manifest()),
        ApkUtils.getMinSdkVersionFromBinaryAndroidManifest(manifest()),
        splitIndex?.let(xml::getAttributeStringValue) ?: "base",
        signers,
    )
}

private fun apkSetIdentity(item: RestoreItem): ApkIdentity {
    val identities = item.parts.map { identity(it, item.id) }
    val base = identities.singleOrNull { it.split == "base" } ?: error("Expected one base APK.")
    val names = identities.map { it.split }.toSet()
    require(names.size == identities.size && (item.splits == null || item.splits == names)) {
        "APK split set is inconsistent."
    }
    require(identities.all { it.version == base.version && it.signers == base.signers } &&
        (item.version == null || base.version == item.version)) {
        "APK versions or signatures differ."
    }
    return base.copy(minSdk = identities.maxOf { it.minSdk })
}

private val touchTime = DateTimeFormatter.ofPattern("uuuuMMddHHmm.ss", Locale.ROOT).withZone(ZoneOffset.UTC)
private val touchStampPattern = Regex("[0-9]{12}\\.[0-9]{2}")

internal fun supportsLegacyInstall(help: String, scoped: Boolean, splits: Boolean): Boolean {
    fun usage(command: String) = Regex("""(?m)^[ \t]*(?:usage: )?pm $command[ \t]+(.+)$""")
        .find(help)?.groupValues?.get(1)
    val args = usage(if (splits) "install-create" else "install") ?: return false
    if (scoped && !Regex("""(?:^|[\s\[])--user\s+""").containsMatchIn(args)) return false
    return !splits || (usage("install-write") != null && usage("install-commit") != null)
}

class RestoreEngine(
    val inspection: Inspection,
    val user: Int,
    private val installation: Installation,
    private val runner: CommandRunner,
    private val experimentalLegacyProfile: Boolean = false,
    private val usableStagingSpace: (Path) -> Long = { Files.getFileStore(it).usableSpace },
) {
    private val source =
        BackupSource(inspection.target, user, installation, runner, experimentalLegacyProfile,
            api = inspection.fields["API level"]?.toIntOrNull(), legacyRoot = inspection.fields["Legacy storage"])
    private val prefix = listOf("-t", inspection.target.transportId.toString())
    private val root = source.root
    // A fresh digest of installed code is required each time. Only the verifier result for
    // those exact bytes is reusable, including across review and execution.
    private val installedSigners = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<String>>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?) = size > 256
        }
    )

    private suspend fun adb(vararg args: String) =
        runner.execute(Command(installation.path, prefix + args, timeoutMs = 600_000)).checked()

    private suspend fun shell(vararg args: String) = adb("shell", *args)

    private suspend fun canonical(path: String) =
        resolveDevicePath(quote(path), experimentalLegacyProfile) { args ->
            runner.execute(Command(installation.path, prefix + "shell" + args))
        }

    private suspend fun state(path: String): String {
        val p = quote(path)
        return shell(
                "if [ -L $p ]; then echo link; elif [ -d $p ]; then echo dir; elif [ -f $p ]; then echo file; elif [ -e $p ]; then echo other; else echo absent; fi"
            )
            .also {
                require(it in setOf("file", "dir", "absent", "link", "other")) {
                    "Unknown target file state."
                }
            }
    }

    private suspend fun digest(path: String, hostReadback: Boolean): String =
        (if (hostReadback) source.readbackDigest(path) else source.sourceDigest(path)).also {
            require(it.matches(Regex("[0-9a-f]{64}")))
        }

    private suspend fun parents(relative: String, create: Boolean) {
        source.validateStorage()
        require(canonical(root) == root) { "Target profile storage is unavailable." }
        var parent = root
        for (component in relative.split('/').dropLast(1)) {
            parent += "/$component"
            when (state(parent)) {
                "absent" -> if (create) shell("mkdir", quote(parent)) else return
                "dir" -> Unit
                else -> error("Unsafe target parent: $parent")
            }
            require(canonical(parent) == parent) { "Target parent changed." }
        }
    }

    private suspend fun assess(item: RestoreItem, apk: ApkIdentity?, tempParent: Path): Assessment {
        source.validate()
        if (apk != null) {
            val api =
                inspection.fields["API level"]?.toIntOrNull()
                    ?: return blocked(item, "Target API level unknown.")
            if (api < 23 && (!experimentalLegacyProfile || api < 8))
                return blocked(item, "Experimental Android support is required (API 8+).")
            if (api < 21 && item.parts.size > 1) return blocked(item, "Split APKs require Android 5 or later.")
            if (api < 23) {
                val help = shell("pm", "help")
                if (!supportsLegacyInstall(help, source.userArguments.isNotEmpty(), item.parts.size > 1))
                    return blocked(item, "Cannot confirm profile-scoped package installation.")
            }
            if (apk.minSdk > api)
                return blocked(item, "Android API level is too low.")
            val abis = inspection.fields["CPU ABIs"]?.split(',')?.map(String::trim)
            if (item.abi != null && item.abi !in abis.orEmpty())
                return blocked(item, "Target ABI is incompatible or unknown.")
            val packages =
                shell("pm", "list", "packages", *source.userArguments.toTypedArray(), item.id)
                    .lineSequence()
                    .filter(String::isNotBlank)
                    .toList()
            require(packages.all { it.startsWith("package:") }) {
                "Unknown package inventory response."
            }
            val installed = "package:${item.id}" in packages
            if (!installed) {
                // Package code is shared across users. Check for a retained or other-profile
                // package.
                val dump = shell("dumpsys", "package", item.id)
                if (Regex("""(?m)^\s*Package \[${Regex.escape(item.id)}]""").containsMatchIn(dump))
                    return blocked(item, "Package already exists outside this profile.")
                return Assessment(
                    item,
                    "Ready to install for user $user. Android checks installation policy.",
                    listOf(Decision.RESTORE, Decision.SKIP),
                )
            }
            val capture = source.inspect(Choice(item.id, "User apps"))
            val version =
                capture.version?.toLongOrNull()
                    ?: return blocked(item, "Installed version unknown.")
            if (version > apk.version) return blocked(item, "A newer version is installed.")
            val hashes = capture.parts.map { it.hash }.sorted()
            if (hashes == item.parts.map { it.part.hash }.sorted())
                return blocked(item, "Matching APK set already installed.")
            val installedBase =
                capture.parts.firstOrNull { it.path.endsWith("/base.apk") }
                    ?: capture.parts.singleOrNull()
                    ?: return blocked(item, "Cannot identify installed base APK.")
            if (signersForInstalled(installedBase, tempParent) != apk.signers)
                return blocked(item, "Installed signing certificates differ or are unknown.")
            return Assessment(
                item,
                "Version $version installed. Replacing app code affects all profiles using it.",
                listOf(Decision.SKIP, Decision.REPLACE),
                hashes.joinToString(),
            )
        }
        val api = inspection.fields["API level"]?.toIntOrNull()
        if (api != null && api < 23) {
            if (!experimentalLegacyProfile || api < 8) return blocked(item, "Experimental Android support is required (API 8+).")
            if (item.kind == Kind.FILE) {
                val usage = runner.execute(Command(installation.path, prefix + listOf("shell", "mv", "--help")))
                val flags = Regex("""(?m)^[ \t]*(?:usage: )?mv \[-([a-zA-Z]+)]""")
                    .find(usage.out + "\n" + usage.err)?.groupValues?.get(1).orEmpty()
                if ('n' !in flags && 'i' !in flags)
                    return blocked(item, "Cannot confirm safe no-overwrite move support.")
                val probe = runner.execute(Command(installation.path, prefix + listOf("shell", "sha256sum", "<", "/dev/null")))
                val readback = probe.exit != 0 || probe.out.trim().substringBefore(' ') !=
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
                if (readback) {
                    if (item.parts.single().part.size !in 0..MAX_READBACK)
                        return blocked(item, "Host SHA-256 readback is limited to 256 MiB per file.")
                    val read = runner.execute(Command(installation.path,
                        prefix + listOf("exec-out", "sh", "-c", legacyRead, "sh", "/dev/null")))
                    if (read.exit != 0 || read.out != "ok" || read.err.isNotEmpty())
                        return blocked(item, "Neither device SHA-256 nor a complete ADB readback is available.")
                }
                return assessSharedPath(item, readback).copy(interactiveMove = 'n' !in flags, hostReadback = readback)
            }
        }
        return assessSharedPath(item)
    }

    private suspend fun signersForInstalled(base: Part, tempParent: Path): List<String> {
        installedSigners[base.hash]?.let { return it }
        require(usableStagingSpace(tempParent) >= base.size) {
            "Insufficient local staging space to verify the installed APK signature."
        }
        val temp = Files.createTempFile(tempParent, "restore-signature-", ".apk")
        try {
            source.copy(base, temp) {}
            if (!verified(temp, base)) return emptyList()
            return signingCertificates(temp).also { signers ->
                if (signers.isNotEmpty()) installedSigners[base.hash] = signers
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private suspend fun assessSharedPath(item: RestoreItem, hostReadback: Boolean = false): Assessment {
        parents(item.id, false)
        val path = "$root/${item.id}"
        return when (state(path)) {
            "absent" -> {
                require(item.kind != Kind.FILE || item.id.contains('/'))
                Assessment(item, "New target", listOf(Decision.RESTORE, Decision.SKIP))
            }
            "dir" ->
                blocked(
                    item,
                    if (item.kind == Kind.DIRECTORY) "Directory already exists."
                    else "Destination is a directory.",
                )
            "file" ->
                if (item.kind != Kind.FILE) blocked(item, "Destination is a file.")
                else {
                    val hash = digest(path, hostReadback)
                    if (hash == item.parts.single().part.hash)
                        blocked(item, "Identical file already present.")
                    else {
                        val options = mutableListOf(Decision.SKIP, Decision.REPLACE)
                        if (state("$path.restored") == "absent") options += Decision.BOTH
                        Assessment(item, "A different file exists.", options, hash)
                    }
                }
            else -> blocked(item, "Destination is a link or unsupported file type.")
        }
    }

    private suspend fun setTimestamp(path: String, seconds: Long): Boolean {
        val stamp = runCatching { touchTime.format(Instant.ofEpochSecond(seconds)) }.getOrNull()
        if (stamp == null || !touchStampPattern.matches(stamp)) return false
        return try {
            shell("TZ=UTC0", "touch", "-c", "-m", "-t", stamp, quote(path))
            true
        } catch (_: AdbFailure) {
            false
        }
    }

    private suspend fun hasTimestamp(path: String, seconds: Long): Boolean = try {
        shell("stat", "-c", "'%Y'", quote(path)).toLongOrNull() == seconds
    } catch (_: AdbFailure) {
        false
    }

    suspend fun review(
        items: List<RestoreItem>,
        progress: (RestoreProgress) -> Unit,
    ): List<Assessment> = review(items, null, progress)

    suspend fun review(
        items: List<RestoreItem>,
        stagingDirectory: Path?,
        progress: (RestoreProgress) -> Unit,
    ): List<Assessment> =
        withContext(Dispatchers.IO) {
            val parent = stagingParent(stagingDirectory)
            items
                .sortedWith(compareBy<RestoreItem> { it.kind.ordinal }.thenBy { it.id })
                .mapIndexed { index, item ->
                    progress(RestoreProgress("Checking compatibility", item.id, index, items.size))
                    try {
                        val apk = if (item.kind == Kind.APK) {
                            require(item.parts.all { verified(it.file, it.part) }) { "Backup APK changed." }
                            apkSetIdentity(item)
                        } else null
                        assess(item, apk, parent)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (lost: SessionLost) {
                        throw lost
                    } catch (failure: Exception) {
                        blocked(item, failure.message ?: "Compatibility check failed.")
                    }
                }
        }

    private fun stagingParent(directory: Path?): Path {
        val parent = (directory ?: Path.of(System.getProperty("java.io.tmpdir"))).toRealPath()
        require(Files.isDirectory(parent)) { "Choose a local staging directory." }
        return parent
    }

    suspend fun execute(
        review: List<Assessment>,
        choices: Map<String, Decision>,
        progress: (RestoreProgress) -> Unit,
        record: (ItemResult) -> Unit,
    ) = execute(review, choices, progress, record, {})

    suspend fun execute(
        review: List<Assessment>,
        choices: Map<String, Decision>,
        progress: (RestoreProgress) -> Unit,
        record: (ItemResult) -> Unit,
        event: (ExecutionEvent) -> Unit,
        stagingDirectory: Path? = null,
    ) =
        withContext(Dispatchers.IO) {
            val requiredLocal = restoreStagingBytes(review, choices)
            val parent = stagingParent(stagingDirectory)
            val available = usableStagingSpace(parent)
            require(available >= requiredLocal) {
                "Restore staging requires $requiredLocal bytes in $parent. $available bytes are available."
            }
            val stage = Files.createTempDirectory(parent, "restore-verified-")
            val copies = mutableListOf<Path>()
            val apkIdentities = mutableMapOf<String, ApkIdentity>()
            var active: String? = null
            try {
                // Freeze and verify all selected bytes before the first target write.
                val prepared =
                    review.mapIndexed { i, row ->
                        val decision = choices.getValue(row.item.id)
                        require(decision in row.options)
                        if (decision == Decision.SKIP) return@mapIndexed row
                        active = row.item.id
                        event(
                            ExecutionEvent(
                                row.item.id,
                                ExecutionStatus.VERIFYING,
                                "Verifying backup",
                            )
                        )
                        progress(RestoreProgress("Verifying backup", row.item.id, i, review.size))
                        val parts =
                            row.item.parts.mapIndexed { j, payload ->
                                val extension = if (row.item.kind == Kind.APK) "apk" else "bin"
                                val dest = stage.resolve("item-$i-$j.$extension")
                                copies.add(dest)
                                val started = System.nanoTime()
                                event(
                                    ExecutionEvent(
                                        row.item.id,
                                        ExecutionStatus.VERIFYING,
                                        "Staging payload",
                                        payload.part.path,
                                    )
                                )
                                copyVerified(payload, dest) { bytes ->
                                    event(
                                        ExecutionEvent(
                                            row.item.id,
                                            ExecutionStatus.VERIFYING,
                                            "Staging payload",
                                            payload.part.path,
                                            bytes,
                                            payload.part.size,
                                        )
                                    )
                                    val seconds = (System.nanoTime() - started) / 1_000_000_000
                                    progress(
                                        RestoreProgress(
                                            "Staging payload",
                                            row.item.id,
                                            i,
                                            review.size,
                                            bytes,
                                            payload.part.size,
                                            if (seconds > 0) bytes / seconds else null,
                                        )
                                    )
                                }
                                event(
                                    ExecutionEvent(
                                        row.item.id,
                                        ExecutionStatus.QUEUED,
                                        "Staged payload verified",
                                        payload.part.path,
                                    )
                                )
                                payload.copy(file = dest)
                            }
                        event(
                            ExecutionEvent(
                                row.item.id,
                                ExecutionStatus.QUEUED,
                                "Backup payloads checked",
                            )
                        )
                        val item = row.item.copy(parts = parts)
                        if (item.kind == Kind.APK) apkIdentities[item.id] = apkSetIdentity(item)
                        row.copy(item = item)
                    }
                active = null
                source.validate()
                // df output differs across Android versions. Use available blocks only when
                // recognizable.
                val required =
                    prepared
                        .filter {
                            choices[it.item.id] != Decision.SKIP && it.item.parts.isNotEmpty()
                        }
                        .groupBy { if (it.item.kind == Kind.APK) "/data" else root }
                for ((volume, rows) in required) {
                    val response =
                        runner.execute(
                            Command(
                                installation.path,
                                prefix + listOf("shell", "df", "-k", quote(volume)),
                            )
                        )
                    val columns =
                        response.out.trim().lineSequence().last().trim().split(Regex("""\s+"""))
                    val freeKiB =
                        if (response.exit == 0 && columns.getOrNull(4)?.endsWith('%') == true)
                            columns.getOrNull(3)?.toLongOrNull()
                        else null
                    val bytes =
                        rows
                            .flatMap { it.item.parts }
                            .fold(0L) { sum, payload -> Math.addExact(sum, payload.part.size) }
                    require(
                        freeKiB == null ||
                            freeKiB >= bytes / 1024 + if (bytes % 1024 == 0L) 0 else 1
                    ) {
                        "Insufficient target space on $volume."
                    }
                }
                val destinations = mutableSetOf<String>()
                for (row in prepared) {
                    val decision = choices.getValue(row.item.id)
                    if (decision == Decision.SKIP) continue
                    val destination =
                        row.item.id + if (decision == Decision.BOTH) ".restored" else ""
                    require(destinations.add(destination)) {
                        "Two selections target $destination. Review the choices again."
                    }
                    active = row.item.id
                    event(
                        ExecutionEvent(
                            row.item.id,
                            ExecutionStatus.VERIFYING,
                            "Validating selection",
                        )
                    )
                    progress(RestoreProgress("Validating selection", row.item.id, 0, prepared.size))
                    require(assess(row.item, apkIdentities[row.item.id], stage) == row) {
                        "Target changed for ${row.item.id}. Review again."
                    }
                    event(ExecutionEvent(row.item.id, ExecutionStatus.QUEUED, "Selection checked"))
                }
                for ((i, row) in prepared.withIndex()) {
                    val item = row.item
                    val decision = choices.getValue(item.id)
                    if (decision == Decision.SKIP) {
                        event(
                            ExecutionEvent(
                                item.id,
                                ExecutionStatus.SKIPPED,
                                "Skipped by restore plan",
                            )
                        )
                        record(ItemResult(item.id, "Skipped"))
                        continue
                    }
                    active = item.id
                    event(ExecutionEvent(item.id, ExecutionStatus.VERIFYING, "Rechecking target"))
                    progress(RestoreProgress("Rechecking target", item.id, i, prepared.size))
                    require(assess(item, apkIdentities[item.id], stage) == row) { "Target changed for ${item.id}. Review again." }
                    source.validate()
                    fun phase(status: ExecutionStatus, name: String) {
                        event(ExecutionEvent(item.id, status, name))
                        progress(RestoreProgress(name, item.id, i, prepared.size))
                    }
                    var warning: String? = null
                    when (item.kind) {
                        Kind.APK -> {
                            phase(ExecutionStatus.TRANSFERRING, "Installing APK set")
                            val args =
                                mutableListOf(
                                    if (item.parts.size == 1) "install" else "install-multiple"
                                )
                            if (decision == Decision.REPLACE) args += "-r"
                            args += source.userArguments
                            args += item.parts.map { it.file.toString() }
                            require(
                                adb(*args.toTypedArray()).lines().any { it.trim() == "Success" }
                            ) {
                                "Android rejected the installation."
                            }
                            phase(ExecutionStatus.VERIFYING, "Verifying installed APKs")
                            val actual = source.inspect(Choice(item.id, "User apps"))
                            require(
                                actual.parts.map { it.hash }.sorted() ==
                                    item.parts.map { it.part.hash }.sorted() &&
                                    (item.version == null ||
                                        actual.version?.toLongOrNull() == item.version)
                            ) {
                                "Installed APK set differs from backup."
                            }
                        }
                        Kind.DIRECTORY -> {
                            phase(ExecutionStatus.TRANSFERRING, "Creating directory")
                            parents(item.id, true)
                            val path = "$root/${item.id}"
                            shell("mkdir", "-p", quote(path))
                            phase(ExecutionStatus.VERIFYING, "Verifying directory")
                            require(state(path) == "dir" && canonical(path) == path)
                        }
                        Kind.FILE -> {
                            val path =
                                "$root/${item.id}" +
                                    if (decision == Decision.BOTH) ".restored" else ""
                            parents(item.id, true)
                            val payload = item.parts.single()
                            val temp =
                                path.substringBeforeLast('/') + "/.restore-" + UUID.randomUUID()
                            phase(ExecutionStatus.TRANSFERRING, "Transferring file")
                            try {
                                require(state(temp) == "absent")
                                adb("push", payload.file.toString(), temp)
                                phase(ExecutionStatus.VERIFYING, "Verifying transfer")
                                require(state(temp) == "file" && digest(temp, row.hostReadback) == payload.part.hash) {
                                    "Transferred bytes differ from backup."
                                }
                                source.validate()
                                parents(item.id, false)
                                val modified = payload.part.modifiedSeconds
                                val timestampSet = if (modified == null) false else {
                                    val set = setTimestamp(temp, modified)
                                    source.validate()
                                    set
                                }
                                if (decision == Decision.REPLACE) {
                                    require(state(path) == "file" && digest(path, row.hostReadback) == row.observed) {
                                        "Destination changed."
                                    }
                                    shell("mv", "-f", quote(temp), quote(path))
                                } else {
                                    require(state(path) == "absent") {
                                        "Destination already exists: $path"
                                    }
                                    // Toolbox mv -i refuses a newly appeared destination on EOF.
                                    if (row.interactiveMove) shell("mv", "-i", quote(temp), quote(path), "<", "/dev/null")
                                    else shell("mv", "-n", quote(temp), quote(path))
                                    require(state(temp) == "absent") {
                                        "Destination appeared during restore."
                                    }
                                }
                                phase(ExecutionStatus.VERIFYING, "Verifying restored file")
                                require(
                                    state(path) == "file" && digest(path, row.hostReadback) == payload.part.hash
                                ) {
                                    "Restored file differs from backup."
                                }
                                if (modified != null && (!timestampSet || !hasTimestamp(path, modified)))
                                    warning = "The target could not preserve the original modification time."
                            } finally {
                                withContext(NonCancellable) {
                                    try {
                                        source.validate()
                                        parents(item.id, false)
                                        shell("rm", "-f", quote(temp))
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                    val destination = item.id + if (decision == Decision.BOTH) ".restored" else ""
                    event(
                        ExecutionEvent(
                            item.id,
                            ExecutionStatus.VERIFIED,
                            if (decision == Decision.BOTH)
                                "Restored as ${destination.substringAfterLast('/')}"
                            else "Target verified",
                            warning = warning,
                        )
                    )
                    active = null
                    record(ItemResult(destination, if (warning == null) "Verified" else "Verified with warnings", warning))
                }
            } catch (failure: Exception) {
                active?.let {
                    val status =
                        if (failure is CancellationException) ExecutionStatus.CANCELLED
                        else ExecutionStatus.FAILED
                    event(ExecutionEvent(it, status, status.label))
                }
                throw failure
            } finally {
                copies.forEach(Files::deleteIfExists)
                Files.deleteIfExists(stage)
            }
        }
}

private suspend fun copyVerified(payload: Payload, dest: Path, progress: (Long) -> Unit) {
    Files.newInputStream(payload.file, LinkOption.NOFOLLOW_LINKS).use { input ->
        Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW).use { output ->
            val buffer = ByteArray(65536)
            var bytes = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                bytes += n
                require(bytes <= payload.part.size) { "Backup payload changed." }
                output.write(buffer, 0, n)
                progress(bytes)
            }
        }
    }
    require(verified(dest, payload.part)) { "Backup payload changed: ${payload.file.fileName}" }
}
