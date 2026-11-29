package local.androidbackup.adb

import local.androidbackup.core.*
import org.junit.Assert.*
import org.junit.Test

class InventoryTest {
    @Test fun modesAndTransportAreSeparateFromSelection() {
        val list = parseInventory("""
            List of devices attached
            A device usb:1-2 model:Test_Phone transport_id:1
            B unauthorized transport_id:2
            C offline
            D recovery
            E sideload
            F disconnected
            G no permissions (check udev rules)
            H bootloader
            192.0.2.1:35125 device transport_id:7
            X
        """.trimIndent().replace("\n", "\r\n"))
        assertEquals(1, list.malformedRows)
        assertEquals(DeviceMode.entries.toSet(), list.devices.map { it.mode }.toSet())
        assertEquals("Test Phone", list.devices.first().model)
        assertEquals(Connection.USB, list.devices.first().connection)
        assertEquals(Connection.NETWORK, list.devices.last().connection)
        assertEquals(2, list.devices.mapNotNull(list::target).size)
    }

    @Test fun ambiguousAndReplacedTransportsInvalidateSessions() {
        val target = DeviceSession("A", 1)
        fun inventory(rows: String) = parseInventory("List of devices attached\n$rows")
        assertTrue(inventory("A device transport_id:1").contains(target))
        for (rows in listOf("", "A device", "A device transport_id:2", "A offline transport_id:1",
            "A device transport_id:1\nA device transport_id:2", "A device transport_id:1\nB device transport_id:1"))
            assertFalse(inventory(rows).contains(target))
        assertThrows(AdbFailure::class.java) { parseInventory("daemon error") }
    }
}
