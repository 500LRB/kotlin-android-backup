package local.androidbackup.restore

import java.nio.file.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.androidbackup.device.legacyStorageRoots
import local.androidbackup.backup.REMOVABLE
import local.androidbackup.backup.removableVolume
import local.androidbackup.backup.removableDestination
import local.androidbackup.backup.AppPreview
import local.androidbackup.backup.MAX_THUMBNAILS
import local.androidbackup.backup.readPreview
import local.androidbackup.backup.MAX_MANIFEST_BYTES
import local.androidbackup.backup.Part
import local.androidbackup.backup.verified

enum class Kind {
    APK,
    DIRECTORY,
    FILE,
}

data class Payload(val file: Path, val part: Part, val signers: List<String>)

data class RestoreItem(
    val id: String,
    val kind: Kind,
    val parts: List<Payload> = emptyList(),
    val version: Long? = null,
    val abi: String? = null,
    val splits: Set<String>? = null,
    val category: String = "",
    val versionName: String? = null,
    val preview: AppPreview? = null,
)

data class Snapshot(val id: UUID, val sourceUser: Int, val items: List<RestoreItem>, val discardedPreviews: Int = 0)

private val hashPattern = Regex("[0-9a-f]{64}")
private val folders = setOf("DCIM", "Pictures", "Movies", "Music", "Download", "Documents")

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

private fun JsonObject.optional(key: String) = get(key)?.jsonPrimitive?.contentOrNull

private fun JsonObject.strings(key: String) =
    getValue(key).jsonArray.map { it.jsonPrimitive.content }

private fun checkManifestDepth(json: String) {
    var depth = 0
    var quoted = false
    var escaped = false
    for (c in json) when {
        escaped -> escaped = false
        quoted && c == '\\' -> escaped = true
        c == '"' -> quoted = !quoted
        !quoted && (c == '[' || c == '{') -> require(++depth <= 32) { "Manifest is nested too deeply." }
        !quoted && (c == ']' || c == '}') -> depth--
    }
}

suspend fun importDirectory(directory: Path, progress: (String) -> Unit = {}): Snapshot =
    withContext(Dispatchers.IO) {
        val root = directory.toRealPath()
        require(!root.fileName.toString().startsWith(".")) {
            "Choose a published backup directory."
        }
        val manifest = root.resolve("manifest.json")
        require(Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            "Missing snapshot manifest."
        }
        require(Files.size(manifest) <= MAX_MANIFEST_BYTES) { "Manifest exceeds 32 MiB." }
        val bytes =
            Files.newInputStream(manifest, LinkOption.NOFOLLOW_LINKS).use {
                it.readNBytes(MAX_MANIFEST_BYTES + 1)
            }
        require(bytes.size <= MAX_MANIFEST_BYTES) { "Manifest exceeds 32 MiB." }
        val manifestText = bytes.decodeToString(throwOnInvalidSequence = true)
        checkManifestDepth(manifestText)
        val json = Json.parseToJsonElement(manifestText).jsonObject
        require(
            json.string("formatVersion") == "1" &&
                json.string("encryption") == "none" &&
                json.string("compression") == "none" &&
                json.string("provider") == "authorized-adb"
        ) {
            "Unsupported backup format."
        }
        require(
            json.string("result") in setOf("Completed and verified", "Completed with warnings")
        ) {
            "Incomplete snapshot."
        }
        val uuid = UUID.fromString(json.string("backupId"))
        Instant.parse(json.string("createdAt"))
        val user = json.string("user").toInt().also { require(it >= 0) }
        val signatures = json.getValue("signerCertificateSha256").jsonObject
        var thumbnailBudget = MAX_THUMBNAILS
        var discarded = 0
        val entries = mutableListOf<RestoreItem>()
        val seen = mutableSetOf<String>()
        fun add(item: RestoreItem) {
            require(seen.add(item.id)) { "Duplicate restore destination: ${item.id}" }
            entries += item
        }
        json.getValue("items").jsonArray.forEachIndexed { i, element ->
            val item = element.jsonObject
            val category = item.string("category")
            val app = category in setOf("User apps", "System apps")
            val source = item.string("source")
            if (!app && "preview" in item) discarded++
            require(item.string("privateData") == "not selected")
            fun relative(path: String): String {
                val legacyRoot = legacyStorageRoots.firstOrNull { user == 0 && source.startsWith("$it/") }
                val prefix = when {
                    category == REMOVABLE -> "/storage/${removableVolume(source)}/"
                    legacyRoot != null -> "$legacyRoot/"
                    else -> "/storage/emulated/$user/"
                }
                require(
                    path.length <= 4096 && path.startsWith(prefix) && path.none(Char::isISOControl)
                )
                val rel = path.removePrefix(prefix)
                val components = rel.split('/')
                require(
                    (if (category == REMOVABLE) components.first() in folders else components.first() == category) &&
                        components.none {
                            it.isEmpty() || it.startsWith('.') || it.equals("cache", true)
                        }
                )
                require(path == source || path.startsWith("$source/")) {
                    "File outside selected folder."
                }
                if (category == REMOVABLE) return removableDestination(path)
                return rel
            }
            if (app) require(source.matches(Regex("[A-Za-z][A-Za-z0-9_.]*")))
            else {
                require(category in folders || category == REMOVABLE) { "Unsupported file category." }
                relative(source)
            }
            val dirs = item.strings("directories")
            require(!app || dirs.isEmpty())
            dirs.forEach { add(RestoreItem(relative(it), Kind.DIRECTORY, category = category)) }
            val parts =
                item.getValue("parts").jsonArray.mapIndexed { j, value ->
                    val obj = value.jsonObject
                    val file = obj.string("file")
                    require(file == "item-$i-$j" + if (app) ".apk" else ".bin") {
                        "Invalid payload reference."
                    }
                    val part =
                        Part(
                            obj.string("originalPath"),
                            obj.string("size").toLong(),
                            obj.string("sha256"),
                            obj.optional("modifiedSeconds")?.toLong(),
                        )
                    require(part.size >= 0 && part.hash.matches(hashPattern))
                    val local = root.resolve(file)
                    progress("Checking $file")
                    require(verified(local, part)) { "Missing, changed or damaged payload: $file" }
                    val signers = if (app) signatures.strings(file) else emptyList()
                    require(signers.all(hashPattern::matches))
                    Payload(local, part, signers)
                }
            require(parts.isNotEmpty() || dirs.isNotEmpty())
            if (app) {
                val splits =
                    item["splitNames"]
                        ?.takeUnless { it == JsonNull }
                        ?.jsonArray
                        ?.map { it.jsonPrimitive.content }
                require(
                    splits == null ||
                        (splits.size == parts.size && splits.distinct().size == splits.size)
                )
                add(
                    RestoreItem(
                        source,
                        Kind.APK,
                        parts,
                        item.optional("versionCode")?.toLong(),
                        item.optional("primaryAbi"),
                        splits?.toSet(),
                        category,
                        item.optional("versionName"),
                        item["preview"]?.let {
                            try {
                                readPreview(root, i, it.jsonObject) { bytes ->
                                    require(bytes <= thumbnailBudget)
                                    thumbnailBudget -= bytes
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                discarded++
                                null
                            }
                        },
                    )
                )
            } else
                parts.forEach {
                    if (category == REMOVABLE) require(it.part.path.removePrefix("/storage/${removableVolume(source)}/").contains('/'))
                    val path = relative(it.part.path)
                    require(path.contains('/')) { "A storage category cannot be a file." }
                    add(RestoreItem(path, Kind.FILE, listOf(it), category = category))
                }
        }
        require(entries.isNotEmpty()) { "Empty snapshot." }
        val files = entries.filter { it.kind == Kind.FILE }.map { it.id }.toSet()
        require(
            entries
                .filter { it.kind != Kind.APK }
                .none { item ->
                    generateSequence(item.id.substringBeforeLast('/', "")) {
                            it.substringBeforeLast('/', "")
                        }
                        .takeWhile { it.isNotEmpty() }
                        .any(files::contains)
                }
        ) {
            "Conflicting file and directory paths."
        }
        Snapshot(uuid, user, entries, discarded)
    }
