package local.androidbackup.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.androidbackup.adb.*
import local.androidbackup.core.*

interface DeviceBridge {
    suspend fun devices(): Inventory
    suspend fun inspect(target: DeviceSession, checkExistingRoot: Boolean, experimentalLegacy: Boolean = false, progress: (ProbeProgress) -> Unit): Inspection
    suspend fun pair(endpoint: String, code: String)
    suspend fun connect(endpoint: String)
    suspend fun discoverWireless(): List<String>
    suspend fun enableTcp(target: DeviceSession) { throw AdbFailure("USB-assisted TCP/IP is unavailable.") }
    suspend fun reboot(target: DeviceSession, mode: RebootMode) { throw AdbFailure("Reboot is unavailable.") }
}

data class ProbeProgress(val phase: String, val completed: Int, val total: Int)

class AndroidBridge(private val installation: Installation, private val runner: CommandRunner) : DeviceBridge {
    private suspend fun run(args: List<String>, input: String? = null, timeout: Long = 8_000) =
        runner.execute(Command(installation.path, args, input, timeout))

    override suspend fun devices() = withContext(Dispatchers.Default) {
        parseInventory(run(listOf("devices", "-l")).checked())
    }

    override suspend fun pair(endpoint: String, code: String) {
        val address = validateEndpoint(endpoint)
        if (!code.matches(Regex("[0-9]{6}"))) throw AdbFailure("Enter the six-digit code currently shown on the device.")
        val reply = run(listOf("pair", address), "$code\n", 25_000)
        if (reply.exit != 0 || !Regex("""(?:^|\s)Successfully paired to\s""").containsMatchIn(reply.out))
            throw AdbFailure("Pairing failed. Check the current pairing port and code, then try again.")
    }

    override suspend fun connect(endpoint: String) {
        val address = validateEndpoint(endpoint)
        val reply = run(listOf("connect", address), timeout = 15_000)
        if (reply.exit != 0 || !Regex("""(?:already )?connected to \Q$address\E""").matches(reply.out.trim()))
            throw AdbFailure("Connection failed. Use the connection port shown on the device and check the network.")
    }

    override suspend fun discoverWireless(): List<String> {
        val output = run(listOf("mdns", "services")).checked()
        if (!output.lineSequence().firstOrNull().orEmpty().startsWith("List of discovered mdns services", true))
            throw AdbFailure("mDNS discovery is unavailable with this ADB installation. Enter the endpoint manually.")
        return output.lineSequence().drop(1).mapNotNull { line ->
            val fields = line.trim().split(Regex("""\s+"""))
            val kind = when (fields.getOrNull(1)?.trimEnd('.')) {
                "_adb-tls-pairing._tcp" -> "Pair"
                "_adb-tls-connect._tcp" -> "Connect"
                else -> return@mapNotNull null
            }
            val endpoint = try { validateEndpoint(fields.last()) } catch (_: AdbFailure) { return@mapNotNull null }
            "$kind • $endpoint"
        }.distinct().toList()
    }

    private suspend fun command(target: DeviceSession, args: List<String>, timeout: Long = 8_000) =
        run(listOf("-t", target.transportId.toString()) + args, timeout = timeout)

    private suspend fun validate(target: DeviceSession) {
        if (!devices().contains(target) || command(target, listOf("get-serialno")).checked() != target.serial)
            throw SessionLost()
    }

    override suspend fun enableTcp(target: DeviceSession) {
        val roster = devices()
        if (roster.devices.none { it.connection == Connection.USB && roster.target(it) == target } ||
            command(target, listOf("get-serialno")).checked() != target.serial) throw SessionLost()
        val output = command(target, listOf("tcpip", "5555"), 15_000).checked()
        if (!output.contains("restarting in TCP mode port: 5555", ignoreCase = true))
            throw AdbFailure("USB-assisted TCP/IP was not confirmed. Check the device before reconnecting.")
    }

    override suspend fun reboot(target: DeviceSession, mode: RebootMode) {
        validate(target)
        if (mode !in setOf(RebootMode.SYSTEM, RebootMode.RECOVERY)) {
            suspend fun property(key: String) = command(target, listOf("shell", "getprop", key)).checked()
            val manufacturer = property("ro.product.manufacturer")
            val api = if (mode == RebootMode.FASTBOOTD) property("ro.build.version.sdk").toIntOrNull() else null
            val dynamic = if (mode == RebootMode.FASTBOOTD) property("ro.boot.dynamic_partitions") else null
            mode.unavailableReason(manufacturer, api, dynamic)?.let { throw AdbFailure(it) }
            validate(target)
        }
        command(target, listOfNotNull("reboot", mode.argument), timeout = 15_000).checked()
    }

    override suspend fun inspect(target: DeviceSession, checkExistingRoot: Boolean, experimentalLegacy: Boolean, progress: (ProbeProgress) -> Unit): Inspection {
        val total = 6
        val warnings = mutableListOf<String>()
        val fields = linkedMapOf<String, String?>()
        fun step(name: String, completed: Int) = progress(ProbeProgress(name, completed, total))
        suspend fun shell(vararg args: String) = command(target, listOf("shell") + args)
        suspend fun optional(label: String, vararg args: String): String? {
            val reply = shell(*args)
            val value = reply.out.trim().takeIf { reply.exit == 0 && it.isNotBlank() }
            if (value == null) warnings += "$label unavailable on this device."
            return value
        }
        fun clean(value: String?) = value?.takeIf { it.length <= 512 && it.none(Char::isISOControl) }


        step("Checking selected connection", 0)
        validate(target)
        step("Reading Android properties", 1)
        val properties = mapOf("Manufacturer" to "ro.product.manufacturer", "Model" to "ro.product.model",
            "Android" to "ro.build.version.release", "API level" to "ro.build.version.sdk",
            "Resource locale" to "persist.sys.locale", "Security patch" to "ro.build.version.security_patch", "CPU ABIs" to "ro.product.cpu.abilist",
            "Build fingerprint" to "ro.build.fingerprint")
        for ((label, key) in properties) fields[label] = clean(optional(label, "getprop", key))
        val api = fields["API level"]?.toIntOrNull()
        if (api != null && api < 23 && !experimentalLegacy)
            throw AdbFailure("Android versions earlier than 6.0 require experimental legacy support in Settings.")
        val legacy = api.allowsLegacyQueries(experimentalLegacy)
        if (legacy && fields["CPU ABIs"] == null) {
            fields["CPU ABIs"] = listOf("ro.product.cpu.abi", "ro.product.cpu.abi2")
                .mapNotNull { clean(optional("Legacy CPU ABI", "getprop", it)) }
                .distinct().joinToString(", ").ifBlank { null }
        }
        if (legacy && fields["Android"] == null && api == 23) fields["Android"] = "6.0 (API 23)"
        if (legacy && (api ?: 23) < 23) warnings += "Experimental backup and restore. Compatibility is untested and operations may fail."
        suspend fun currentUser() = readCurrentUser(legacy) { args -> shell(*args.toTypedArray()) }
        val dynamic = shell("getprop", "ro.boot.dynamic_partitions")
        fields["Dynamic partitions"] = dynamic.out.trim().takeIf { dynamic.exit == 0 && it in setOf("true", "false") }
        fields["Kernel"] = clean(optional("Kernel", "uname", "-r"))
        step("Reading users and package inventory", 2)
        val user = currentUser()
        fields["Current user"] = user?.toString()
        if (user == null) warnings += "Current Android user could not be verified."
        fields["Visible user IDs"] = optional("User list", "pm", "list", "users")?.let {
            Regex("""UserInfo\{(\d+):""").findAll(it).map { m -> m.groupValues[1] }.distinct().joinToString(", ").ifEmpty { null }
        }
        if (legacy && api != null && api in 8..22 && user == 0) {
            fields["Legacy storage"] = try { legacyPrimary(api) { args -> shell(*args.toTypedArray()) } }
            catch (_: AdbFailure) { null }
        }
        val count = user?.let {
            val reply = if (legacy && api in 8..16 && it == 0) shell("pm", "list", "packages")
                else shell("pm", "list", "packages", "--user", it.toString())
            withContext(Dispatchers.Default) { parsePackageCount(reply) }
        }
        if (count == null) warnings += "Package count unavailable for the current Android user."
        step("Reading battery, memory and storage", 3)
        fields["Battery"] = optional("Battery", "dumpsys", "battery")?.let(::batteryPercent)
        fields["RAM"] = optional("Memory", "cat", "/proc/meminfo")?.let {
            Regex("""(?m)^MemTotal:\s*(\d+) kB\s*$""").find(it)?.groupValues?.get(1)?.let { size -> "$size KiB" }
        }
        fields["Available data storage"] = optional("Data storage", "df", "-k", "/data")?.let { result ->
            result.lineSequence().map { it.trim().split(Regex("""\s+""")) }.lastOrNull {
                it.size >= 6 && it.last() == "/data" && it[3].toLongOrNull()?.let { size -> size >= 0 } == true
            }?.get(3)?.let { "$it KiB" }
        }
        val features = command(target, listOf("features"))
        fields["ADB features"] = if (features.exit == 0) clean(features.out.trim().lines().joinToString(", ")) else null
        step(if (checkExistingRoot) "Checking existing root • approval may be pending" else "Checking shell privileges", 4)
        val identity = clean(optional("Shell identity", "id", "-u"))
        val uid = if (legacy && identity != null && identity.startsWith("uid="))
            Regex("""^uid=(\d+)\(""").find(identity)?.groupValues?.get(1)
        else identity
        val root = when {
            uid == "0" -> RootState.SHELL
            uid?.toIntOrNull() == null -> RootState.UNKNOWN
            else -> {
                val su = shell("command", "-v", "su")
                when {
                    su.exit == 1 && su.out.isBlank() && su.err.isBlank() -> RootState.UNAVAILABLE
                    su.exit != 0 || su.out.isBlank() -> RootState.UNKNOWN
                    !checkExistingRoot -> RootState.UNCHECKED
                    user == null -> {
                        warnings += "Current user could not be confirmed for the root check."
                        RootState.UNKNOWN
                    }
                    else -> try {
                        validate(target)
                        if (currentUser() != user) throw SessionLost()
                        classifyRoot(command(target, listOf("shell", "su", "-c", "id"), 15_000))
                    } catch (_: CommandTimeout) {
                        warnings += "Root check timed out. Approval could not be confirmed."
                        RootState.UNKNOWN
                    }
                }
            }
        }
        val profileKey = user?.let {
            try {
                val reply = shell("settings", "--user", it.toString(), "get", "secure", "android_id")
                if (reply.exit == 0) profileKey(reply.out.trim(), it) else null
            } catch (_: AdbFailure) {
                null
            }
        }
        if (profileKey == null) warnings += "Stable device identity unavailable. App previews are session-only."
        step("Revalidating connection and user", 5)
        validate(target)
        if (currentUser() != user) throw SessionLost()
        step("Inspection complete", total)
        return Inspection(target, fields.toMap(), root, count, warnings.distinct(), profileKey)
    }
}

// The shell's Android ID survives transport changes. Never fall back to an ADB address or model.
private fun profileKey(androidId: String, user: Int): String? {
    val id = androidId.lowercase()
    if (!id.matches(Regex("[0-9a-f]{8,16}")) || id.toSet().size == 1 || id == "9774d56d682e549c") return null
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    return java.util.HexFormat.of().formatHex(digest.digest("android-id:$id:$user".encodeToByteArray()))
}

internal fun classifyRoot(reply: Reply): RootState = when {
    reply.exit == 0 && Regex("""^uid=0(?:\D|$)""").containsMatchIn(reply.out.trim()) -> RootState.AVAILABLE
    reply.exit == 0 && Regex("""^uid=[1-9]\d*(?:\D|$)""").containsMatchIn(reply.out.trim()) -> RootState.UNAVAILABLE
    reply.exit != 0 && listOf("denied", "not allowed").any { (reply.err + reply.out).contains(it, true) } -> RootState.DENIED
    else -> RootState.UNKNOWN
}

private val packageRow = Regex("""package:[\w.]+""")

internal fun parsePackageCount(reply: Reply): Int? {
    if (reply.exit != 0) return null
    var count = 0
    for (line in reply.out.lineSequence().filter(String::isNotBlank)) {
        if (!packageRow.matches(line.trim())) return null
        count++
    }
    return count
}

internal fun batteryPercent(text: String): String? {
    fun number(field: String) = Regex("""(?m)^\s*$field:\s*(\d+)\s*$""").find(text)?.groupValues?.get(1)?.toLongOrNull()
    val level = number("level") ?: return null
    val scale = number("scale") ?: return null
    if (scale !in 1..Int.MAX_VALUE.toLong() || level !in 0..scale) return null
    return "${level * 100 / scale}%"
}
