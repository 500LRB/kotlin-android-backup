package local.androidbackup.backup

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private const val MAX_JOURNAL = 256 * 1024

data class InterruptedBackup(
    val operation: UUID, val planKey: String, val status: String,
    val count: Int, val completed: Int, val hasSelection: Boolean,
) {
    fun matches(plan: BackupPlan) = plan.stagingKey() == planKey
}

data class RecoveryListing(val entries: List<InterruptedBackup>, val unreadable: Int)

// Older journals and very large selections still support manual reselection and key comparison.
internal fun BackupPlan.recoverySelection(): JsonArray? {
    if (items.size > 2048) return null
    val selection = buildJsonArray {
        for (item in items) add(buildJsonObject {
            put("id", item.choice.id)
            put("category", item.choice.category)
            put("directory", item.choice.directory)
        })
    }
    return selection.takeIf { it.toString().encodeToByteArray().size <= MAX_JOURNAL - 1024 }
}

private fun journal(folder: Path): JsonObject {
    require(Files.isDirectory(folder, NOFOLLOW_LINKS))
    val file = folder.resolve("journal.json")
    require(Files.isRegularFile(file, NOFOLLOW_LINKS))
    val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_JOURNAL + 1) }
    require(bytes.size <= MAX_JOURNAL)
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    checkManifestDepth(text)
    val json = Json.parseToJsonElement(text).jsonObject
    require(folder.fileName.toString() == ".incomplete-" + json.getValue("planSha256").jsonPrimitive.content)
    return json
}

private val stagingName = Regex("[.]incomplete-[0-9a-f]{64}")

suspend fun interruptedBackups(destination: Path): RecoveryListing = withContext(Dispatchers.IO) {
    val entries = mutableListOf<InterruptedBackup>()
    var unreadable = 0
    Files.newDirectoryStream(destination.toRealPath(), ".incomplete-*").use { paths ->
        for (path in paths) {
            ensureActive()
            if (!stagingName.matches(path.fileName.toString())) continue
            try {
                val json = journal(path)
                val id = UUID.fromString(json.getValue("operation").jsonPrimitive.content)
                val status = json.getValue("status").jsonPrimitive.content
                if (status == "Committed $id") continue
                require(status in setOf("In progress", "Failed", "Cancelled", "Published $id, completion unconfirmed"))
                val count = json.getValue("payloadCount").jsonPrimitive.int
                val completed = json.getValue("completedThisRun").jsonPrimitive.int
                require(completed in 0..count)
                entries += InterruptedBackup(id, json.getValue("planSha256").jsonPrimitive.content,
                    status, count, completed, "selection" in json)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                unreadable++
            }
            require(entries.size <= 1000) { "Too many interrupted backups to display." }
        }
    }
    RecoveryListing(entries, unreadable)
}

suspend fun recoveryChoices(destination: Path, entry: InterruptedBackup): Set<Choice> = withContext(Dispatchers.IO) {
    require(stagingName.matches(".incomplete-${entry.planKey}") && entry.status in setOf("In progress", "Cancelled", "Failed"))
    val json = journal(destination.toRealPath().resolve(".incomplete-${entry.planKey}"))
    require(json.getValue("operation").jsonPrimitive.content == entry.operation.toString() &&
        json.getValue("status").jsonPrimitive.content == entry.status) { "Journal changed. Refresh interrupted backups." }
    val values = json.getValue("selection").jsonArray
    require(values.size in 1..2048)
    values.map { element ->
        val item = element.jsonObject
        val id = item.getValue("id").jsonPrimitive.content
        val category = item.getValue("category").jsonPrimitive.content
        require(id.length in 1..4096 && id.none(Char::isISOControl))
        require(category in publicFolders || category in setOf(REMOVABLE, "User apps", "System apps"))
        Choice(id, category, item.getValue("directory").jsonPrimitive.boolean)
    }.toSet().also { require(it.size == values.size) }
}
