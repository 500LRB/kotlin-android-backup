package local.androidbackup.adb

import kotlinx.coroutines.runBlocking
import local.androidbackup.device.AndroidBridge
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path

class WirelessTest {
    private val adb = Installation(Path.of("adb"), "1.0.41", null)
    @Test fun tcpRestartRequiresFreshUniqueUsbAndMatchingSerial() = runBlocking {
        val target = local.androidbackup.core.DeviceSession("USB", 7)
        var row = "USB device usb:1-2 transport_id:7"
        var serial = "USB"
        var restarts = 0
        val bridge = AndroidBridge(adb) { request ->
            Reply(0, when (request.args) {
                listOf("devices", "-l") -> "List of devices attached\n$row"
                listOf("-t", "7", "get-serialno") -> serial
                listOf("-t", "7", "tcpip", "5555") -> {
                    restarts++
                    "restarting in TCP mode port: 5555"
                }
                else -> error("Unexpected command")
            }, "")
        }
        bridge.enableTcp(target)
        serial = "other"
        assertTrue(runCatching { bridge.enableTcp(target) }.exceptionOrNull() is SessionLost)
        serial = "USB"
        row = "USB device transport_id:7"
        assertTrue(runCatching { bridge.enableTcp(target) }.exceptionOrNull() is SessionLost)
        assertEquals(1, restarts)
    }

    @Test fun numericEndpointsOnly() {
        assertEquals("[fd00::1]:12345", validateEndpoint(" [fd00::1]:12345 "))
        for (input in listOf("example.com:1", "293.3.2.1:123", "127.0.0.1:65536", "-connect", "127.0.0.1:80;id",
            "[not::hex]:20", "0.0.0.1:0", "192.168.0.1", "192.168.00.1:80"))
            assertThrows(AdbFailure::class.java) { validateEndpoint(input) }
    }

    @Test fun pairingSecretTravelsOnlyThroughStdinAndIsNeverEchoed() {
        val endpoint = "192.0.2.33:1234"
        val bridge = AndroidBridge(adb) { req ->
            assertEquals(listOf("pair", endpoint), req.args)
            assertEquals("123456\n", req.input)
            Reply(0, "Failed to pair; 123456", "")
        }
        val error = assertThrows(AdbFailure::class.java) { runBlocking { bridge.pair(endpoint, "123456") } }
        assertFalse(error.message!!.contains("123456"))
        assertThrows(AdbFailure::class.java) { runBlocking { bridge.pair(endpoint, "12345") } }
    }

    @Test fun successfulPairAndConnectAreDistinctCommands() = runBlocking {
        val bridge = AndroidBridge(adb) { req ->
            when (req.args.first()) {
                "pair" -> Reply(0, "Enter pairing code: Successfully paired to 192.0.2.1:1111 [guid=test]", "")
                "connect" -> Reply(0, "already connected to 192.0.2.1:2222", "")
                else -> Reply(0, "List of discovered mdns services\nphone _adb-tls-connect._tcp. 192.0.2.1:2222\nother _http._tcp. 192.0.2.42:80", "")
            }
        }
        bridge.pair("192.0.2.1:1111", "123456")
        bridge.connect("192.0.2.1:2222")
        assertEquals(listOf("Connect • 192.0.2.1:2222"), bridge.discoverWireless())
        val failed = AndroidBridge(adb) { Reply(0, "cannot connect", "") }
        assertThrows(AdbFailure::class.java) { runBlocking { failed.connect("192.0.2.1:2222") } }
        Unit
    }
}
