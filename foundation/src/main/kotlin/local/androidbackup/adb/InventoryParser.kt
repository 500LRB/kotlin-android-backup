package local.androidbackup.adb

import local.androidbackup.core.*

fun parseInventory(text: String): Inventory {
    val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty).iterator()
    if (!lines.hasNext() || lines.next() != "List of devices attached")
        throw AdbFailure("Unexpected ADB device list. Check Platform Tools and refresh.")
    val devices = mutableListOf<Device>()
    var malformed = 0
    for (line in lines) {
        val parts = line.split(Regex("""\s+"""))
        if (parts.size < 2 || parts[0].length > 255 || parts[0].any { it.isISOControl() }) {
            malformed++
            continue
        }
        fun attribute(name: String) = parts.drop(2).firstOrNull { it.startsWith("$name:") }
            ?.substringAfter(':')?.takeIf { it.isNotBlank() && it.length <= 255 && it.none(Char::isISOControl) }
        val mode = when (parts[1]) {
            "device" -> DeviceMode.AUTHORIZED
            "unauthorized", "authorizing" -> DeviceMode.UNAUTHORIZED
            "offline" -> DeviceMode.OFFLINE
            "disconnected" -> DeviceMode.DISCONNECTED
            "recovery" -> DeviceMode.RECOVERY
            "sideload" -> DeviceMode.SIDELOAD
            "no" if parts.getOrNull(2) == "permissions" -> DeviceMode.NO_PERMISSIONS
            else -> DeviceMode.UNKNOWN
        }
        val serial = parts[0]
        val connection = when {
            attribute("usb") != null -> Connection.USB
            serial.startsWith("emulator-") -> Connection.EMULATOR
            serial.endsWith("._adb-tls-connect._tcp") || Regex(""".+:\d+""").matches(serial) -> Connection.NETWORK
            else -> Connection.UNKNOWN
        }
        devices += Device(serial, attribute("transport_id")?.toLongOrNull()?.takeIf { it > 0 },
            attribute("model")?.replace('_', ' '), mode, connection)
    }
    return Inventory(devices, malformed)
}
