package local.androidbackup.device

import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.core.DeviceSession
import org.junit.Assert.*
import org.junit.Test

class RebootTest {
    private val target = DeviceSession("phone", 7)
    private val calls = mutableListOf<List<String>>()
    private var manufacturer = "Google"
    private var api = "34"
    private var dynamic = "true"
    private var transport = 7
    private val bridge =
        AndroidBridge(
            Installation(Path.of("adb"), "1.0.41", null),
            CommandRunner { command ->
                val args = command.args
                calls += args
                val result =
                    when (args) {
                        listOf("devices", "-l") ->
                            "List of devices attached\nphone device transport_id:$transport\nother device transport_id:9"
                        else -> {
                            assertEquals(listOf("-t", "7"), args.take(2))
                            when (args.drop(2)) {
                                listOf("get-serialno") -> "phone"
                                listOf("shell", "getprop", "ro.product.manufacturer") ->
                                    manufacturer
                                listOf("shell", "getprop", "ro.build.version.sdk") -> api
                                listOf("shell", "getprop", "ro.boot.dynamic_partitions") -> dynamic
                                else -> {
                                    assertEquals("reboot", args[2])
                                    ""
                                }
                            }
                        }
                    }
                Reply(0, result, "")
            },
        )

    @Test
    fun mapsEveryModeToAnExplicitTransport() = runBlocking {
        val expected =
            mapOf(
                RebootMode.SYSTEM to emptyList(),
                RebootMode.RECOVERY to listOf("recovery"),
                RebootMode.BOOTLOADER to listOf("bootloader"),
                RebootMode.FASTBOOTD to listOf("fastboot"),
                RebootMode.DOWNLOAD to listOf("download"),
            )
        for ((mode, arguments) in expected) {
            manufacturer = if (mode == RebootMode.DOWNLOAD) "Samsung" else "Google"
            calls.clear()
            bridge.reboot(target, mode)
            assertEquals(listOf("-t", "7", "reboot") + arguments, calls.last())
        }
    }

    @Test
    fun unsupportedModesAndChangedTransportNeverReboot() = runBlocking {
        assertTrue(
            runCatching { bridge.reboot(target, RebootMode.DOWNLOAD) }.exceptionOrNull()
                is AdbFailure
        )
        api = "28"
        assertTrue(
            runCatching { bridge.reboot(target, RebootMode.FASTBOOTD) }.exceptionOrNull()
                is AdbFailure
        )
        api = "34"
        dynamic = ""
        assertTrue(
            runCatching { bridge.reboot(target, RebootMode.FASTBOOTD) }.exceptionOrNull()
                is AdbFailure
        )
        manufacturer = "Samsung"
        assertTrue(
            runCatching { bridge.reboot(target, RebootMode.BOOTLOADER) }.exceptionOrNull()
                is AdbFailure
        )
        transport = 8
        assertTrue(
            runCatching { bridge.reboot(target, RebootMode.SYSTEM) }.exceptionOrNull()
                is SessionLost
        )
        assertFalse(calls.any { "reboot" in it })
    }
}
