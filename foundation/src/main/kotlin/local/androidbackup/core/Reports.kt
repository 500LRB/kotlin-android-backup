package local.androidbackup.core

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

enum class ReportFormat(val extension: String) { JSON("json"), TEXT("txt") }
enum class ReportItemKind { APPLICATION, FILE, FOLDER }
enum class ReportWarning(val description: String) {
    SIGNATURE("Signing certificate unverified"),
    TIMESTAMP("Original timestamp not preserved"),
    EXCLUDED("Unsupported paths skipped"),
    METADATA("Metadata-only final source recheck"),
    OTHER("Verification limitation"),
}

// The export boundary deliberately accepts no identifiers, device strings, paths or raw log text.
data class ReportRow(val kind: ReportItemKind, val status: ExecutionStatus?, val warning: ReportWarning? = null)

class OperationReport(
    private val backup: Boolean, private val outcome: ExecutionStatus,
    private val warnings: Int, private val rows: List<ReportRow>,
) {
    private val verified = rows.count { it.status == ExecutionStatus.VERIFIED }
    private val skipped = rows.count { it.status == ExecutionStatus.SKIPPED }
    private val result = when {
        outcome == ExecutionStatus.CANCELLED -> "Cancelled"
        outcome == ExecutionStatus.FAILED && verified == 0 -> "Failed"
        verified != rows.size || outcome != ExecutionStatus.VERIFIED -> "Partially completed"
        warnings > 0 -> "Completed with warnings"
        else -> "Completed and verified"
    }

    private fun summary() = buildJsonObject {
        put("operation", if (backup) "Backup" else "Restore")
        put("result", result)
        put("items", rows.size)
        put("verified", verified)
        put("skipped", skipped)
        put("warnings", warnings)
    }

    private fun detail(index: Int, row: ReportRow) = buildJsonObject {
        put("item", index + 1)
        put("kind", row.kind.name)
        put("status", when (row.status) {
            null, ExecutionStatus.QUEUED -> "Pending"
            ExecutionStatus.VERIFYING, ExecutionStatus.TRANSFERRING, ExecutionStatus.REUSED -> "Incomplete"
            else -> row.status.label
        })
        put("reason", when (row.status) {
            ExecutionStatus.VERIFIED -> row.warning?.description ?: if (backup) "Snapshot committed" else "Target verified"
            ExecutionStatus.SKIPPED -> "Skipped by reviewed plan"
            ExecutionStatus.CANCELLED -> "Operation cancelled"
            ExecutionStatus.FAILED -> "Operation failed before confirmation"
            else -> "Completion unconfirmed"
        })
        put("retry", when {
            row.status == ExecutionStatus.VERIFIED -> "Not needed"
            backup -> "Recheck source and review before retry"
            else -> "Reconcile target and review before retry"
        })
    }

    suspend fun export(directory: Path, format: ReportFormat): Path = withContext(Dispatchers.IO) {
        val file = directory.toRealPath().resolve("report-${UUID.randomUUID()}.${format.extension}")
        val json = format == ReportFormat.JSON
        fun line(obj: JsonObject) = obj.entries.joinToString("  ") { "${it.key}=${it.value.jsonPrimitive.content}" }
        Files.newBufferedWriter(file, CREATE_NEW, NOFOLLOW_LINKS).use { writer ->
            if (json) writer.write(summary().toString().dropLast(1) + ",\"details\":[")
            else writer.write(line(summary()) + "\n")
            rows.forEachIndexed { index, row ->
                ensureActive()
                val obj = detail(index, row)
                if (json) {
                    if (index > 0) writer.write(",")
                    writer.write(obj.toString())
                } else writer.write(line(obj) + "\n")
            }
            if (json) writer.write("]}\n")
        }
        file
    }
}
