package local.androidbackup.adb

import java.net.InetAddress

fun validateEndpoint(value: String): String {
    val endpoint = value.trim()
    val host = endpoint.substringBeforeLast(':', "")
    val port = endpoint.substringAfterLast(':').takeIf { it.matches(Regex("[0-9]{1,5}")) }?.toIntOrNull()
    val validHost = if (host.startsWith('[') && host.endsWith(']')) {
        val literal = host.drop(1).dropLast(1)
        // A numeric IPv6 literal only. Never ask the resolver for an arbitrary name.
        ':' in literal && literal.matches(Regex("[0-9a-fA-F:.]+")) &&
            runCatching { InetAddress.getByName(literal) }.isSuccess
    } else {
        val octets = host.split('.')
        octets.size == 4 && octets.all { it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() <= 255 }
    }
    if (port == null || port !in 1..65535 || !validHost)
        throw AdbFailure("Enter the device IP and port, such as 192.168.1.20:37123 or [fd00::2]:37123.")
    return endpoint
}
