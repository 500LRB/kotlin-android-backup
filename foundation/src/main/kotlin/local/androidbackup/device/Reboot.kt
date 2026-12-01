package local.androidbackup.device

import local.androidbackup.core.Inspection

enum class RebootMode(val label: String, internal val argument: String?) {
    SYSTEM("System", null),
    RECOVERY("Recovery", "recovery"),
    BOOTLOADER("Bootloader/Fastboot", "bootloader"),
    FASTBOOTD("Fastbootd", "fastboot"),
    DOWNLOAD("Download mode", "download"),
}

internal fun RebootMode.unavailableReason(
    manufacturer: String?,
    api: Int?,
    dynamic: String?,
): String? {
    val samsung = manufacturer.equals("samsung", ignoreCase = true)
    return when (this) {
        RebootMode.SYSTEM,
        RebootMode.RECOVERY -> null
        RebootMode.DOWNLOAD -> if (samsung) null else "Requires a Samsung device."
        RebootMode.BOOTLOADER,
        RebootMode.FASTBOOTD ->
            when {
                manufacturer.isNullOrBlank() -> "Device manufacturer is unknown."
                samsung -> "This device family uses Download mode."
                this == RebootMode.FASTBOOTD && (api == null || api < 29 || dynamic != "true") ->
                    "Requires Android 10 or newer and reported dynamic partitions."
                else -> null
            }
    }
}

fun RebootMode.unavailableReason(info: Inspection): String? =
    unavailableReason(
        info.fields["Manufacturer"],
        info.fields["API level"]?.toIntOrNull(),
        info.fields["Dynamic partitions"],
    )
