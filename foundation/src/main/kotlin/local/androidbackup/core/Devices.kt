package local.androidbackup.core

enum class DeviceMode(val label: String, val guidance: String) {
    AUTHORIZED("Authorized", "Ready for read-only inspection."),
    UNAUTHORIZED("Unauthorized", "Unlock the device and approve the Android USB debugging dialog."),
    OFFLINE("Offline", "Reconnect the device and refresh."),
    DISCONNECTED("Disconnected", "Select the device again after it reconnects."),
    RECOVERY("Recovery", "Boot Android to inspect this device."),
    SIDELOAD("Sideload", "Inspection is unavailable in sideload mode."),
    NO_PERMISSIONS("USB permission required", "Check your distribution’s Android udev rules and reconnect."),
    UNKNOWN("Unknown mode", "Refresh after Android starts.")
}

enum class Connection(val label: String) { USB("USB"), NETWORK("Network"), EMULATOR("Emulator"), UNKNOWN("Unknown transport") }

data class DeviceSession(val serial: String, val transportId: Long)

data class Device(
    val serial: String, val transportId: Long?, val model: String?, val mode: DeviceMode,
    val connection: Connection
)

data class Inventory(val devices: List<Device>, val malformedRows: Int = 0) {
    fun target(device: Device): DeviceSession? {
        val id = device.transportId ?: return null
        if (device.mode != DeviceMode.AUTHORIZED || device !in devices) return null
        if (devices.count { it.serial == device.serial } != 1 || devices.count { it.transportId == id } != 1) return null
        return DeviceSession(device.serial, id)
    }

    fun contains(target: DeviceSession): Boolean = devices.any {
        it.serial == target.serial && it.transportId == target.transportId && target(it) == target
    }
}

enum class RootState(val label: String) {
    SHELL("Privileged ADB shell"), AVAILABLE("Existing root approved"), DENIED("Approval denied"),
    UNAVAILABLE("Unavailable to this shell"), UNCHECKED("Approval required to test"), UNKNOWN("Unknown")
}

enum class Access(val label: String) { ADB("ADB"), COMPANION("Companion"), ROOT("Root"), UNKNOWN("Unsupported/unknown") }
enum class Availability(val label: String) { AVAILABLE("Available"), UNKNOWN("Unknown"), UNAVAILABLE("Unavailable") }

data class Capability(val method: Access, val availability: Availability, val reason: String)
data class Feature(val name: String, val backup: Capability, val restore: Capability)
data class Inspection(
    val target: DeviceSession, val fields: Map<String, String?>, val root: RootState,
    val packageCount: Int?, val warnings: List<String>,
    // Local presentation cache only. Excluded from fields, reports and portable snapshots.
    val profileKey: String? = null,
) {
    fun report(): String = buildString {
        fields.forEach { (key, value) -> appendLine("$key: ${value ?: "Unknown"}") }
        appendLine("Root: ${root.label}")
        appendLine("Packages in current user: ${packageCount ?: "Unknown"}")
        appendLine("Companion: Not evaluated")
    }

    fun capabilities(attemptWithoutRoot: Boolean): List<Feature> {
        val cannotRestore = Capability(Access.UNKNOWN, Availability.UNAVAILABLE, "Read-only report.")
        val report = Capability(Access.ADB, Availability.AVAILABLE, "Copy the inspected fields as a local text report. Unknowns are included.")
        val apkBackup = Capability(Access.ADB, Availability.UNKNOWN, "Review the selected package to check readable APK components.")
        val restoreApks = Capability(Access.ADB, Availability.UNKNOWN, "Restore review checks the APK set against this target.")
        val privateData = Capability(Access.ROOT, Availability.UNAVAILABLE,
            if (attemptWithoutRoot) "No implemented non-root provider for private data." else "Privileged backup and restore providers are not implemented.")
        val personal = Capability(Access.COMPANION, Availability.UNAVAILABLE, "The optional companion provider is planned.")
        return listOf(Feature("Device information report", report, cannotRestore),
            Feature("Application APKs", apkBackup, restoreApks), Feature("Private app data", privateData, privateData),
            Feature("Contacts", personal, personal))
    }
}
