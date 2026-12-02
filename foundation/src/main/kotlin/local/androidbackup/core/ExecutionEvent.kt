package local.androidbackup.core

enum class ExecutionStatus(val label: String) {
    QUEUED("Queued"),
    TRANSFERRING("Transferring"),
    VERIFYING("Verifying"),
    REUSED("Reused"),
    VERIFIED("Verified"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
    SKIPPED("Skipped"),
}

/** Engine milestone or byte update for a reviewed item and, when applicable, one component. */
data class ExecutionEvent(
    val item: String,
    val status: ExecutionStatus,
    val phase: String,
    val component: String? = null,
    val bytes: Long? = null,
    val total: Long? = null,
    val warning: String? = null,
)
