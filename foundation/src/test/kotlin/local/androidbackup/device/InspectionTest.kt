package local.androidbackup.device

import kotlinx.coroutines.runBlocking
import local.androidbackup.adb.*
import local.androidbackup.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path

class InspectionTest {
    private val target = DeviceSession("SECOND", 17)
    private class Phone : CommandRunner {
        val commands = mutableListOf<List<String>>()
        var uid = "2000"
        var serial = "SECOND"
        var user = "10"
        var androidId = "null"
        var switchUser = false
        var rootReply = Reply(1, "", "Permission denied")
        var suLookup = Reply(0, "/system/bin/su", "")
        var rootTimesOut = false
        var api = ""
        var legacyUserReport: String? = null
        var inventory = "FIRST device transport_id:1\nSECOND device transport_id:17"
        override suspend fun execute(request: Command): Reply {
            val args = request.args
            commands.add(args)
            fun ok(value: String) = Reply(0, value, "")
            if (args == listOf("devices", "-l")) return ok("List of devices attached\n$inventory")
            assertEquals(listOf("-t", "17"), args.take(2))
            return when (args.drop(2).joinToString(" ")) {
                "get-serialno" -> ok(serial)
                "features" -> ok("shell_v2\nstat_v2")
                "shell settings --user $user get secure android_id" -> ok(androidId)
                "shell getprop ro.product.model" -> ok("Test phone")
                "shell getprop ro.build.version.sdk" -> ok(api)
                "shell getprop ro.product.cpu.abi" -> ok("armeabi-v7a")
                "shell getprop ro.product.cpu.abi2" -> ok("armeabi")
                "shell am get-current-user" -> if (legacyUserReport != null) Reply(1, "", "Unknown command")
                    else ok(user).also { if (switchUser) user = "11" }
                "shell dumpsys activity activities" -> ok(legacyUserReport.orEmpty()).also {
                    if (switchUser) legacyUserReport = "mCurrentUser=11"
                }
                "shell pm list users" -> ok("Users:\n UserInfo{10:Work:30}")
                "shell pm list packages --user 10" -> ok("package:local.app\npackage:local.two")
                "shell dumpsys battery" -> ok("level: 32\n scale: 64")
                "shell cat /proc/meminfo" -> ok("MemTotal: 12345 kB")
                "shell df -k /data" -> ok("/dev/block/dm-test 9000 1000 8000 11% /data")
                "shell id -u" -> ok(uid)
                "shell command -v su" -> suLookup
                "shell su -c id" -> if (rootTimesOut) throw CommandTimeout() else rootReply
                else -> Reply(1, "", "unavailable")
            }
        }
        fun bridge() = AndroidBridge(Installation(Path.of("adb"), "1.0.41", null), this)
    }

    @Test fun localProfileIdentityIsIndependentOfTransportAndScopedToDeviceAndUser() = runBlocking {
        val phone = Phone()
        suspend fun inspect() = phone.bridge().inspect(target.copy(serial = phone.serial), false) {}
        assertNull(inspect().profileKey)
        phone.androidId = "9774d56d682e549c"
        assertNull(inspect().profileKey)
        phone.androidId = "abcdef0123456789"
        val usb = inspect()
        assertNotNull(usb.profileKey)
        assertFalse(usb.report().contains(phone.androidId))
        assertFalse(usb.report().contains(requireNotNull(usb.profileKey)))
        phone.serial = "192.0.2.1:5555"
        phone.inventory = "${phone.serial} device transport_id:17"
        assertEquals(usb.profileKey, inspect().profileKey)
        phone.user = "11"
        assertNotEquals(usb.profileKey, inspect().profileKey)
        phone.user = "10"
        phone.androidId = "fedcba9876543210"
        assertNotEquals(usb.profileKey, inspect().profileKey)
    }

    @Test fun legacyInspectionRequiresOptInAndNeverGuessesTheActiveProfile() = runBlocking {
        val phone = Phone().apply { api = "22"; legacyUserReport = "mCurrentUser=10" }
        assertThrows(AdbFailure::class.java) { runBlocking { phone.bridge().inspect(target, false) {} } }
        val info = phone.bridge().inspect(target, false, experimentalLegacy = true) {}
        assertEquals("10", info.fields["Current user"])
        assertEquals("armeabi-v7a, armeabi", info.fields["CPU ABIs"])
        assertTrue(info.warnings.any { it.contains("Experimental backup and restore") })
        phone.api = "23"
        phone.legacyUserReport = "mCurrentUser=10\nmCurrentUser=11"
        assertNull(phone.bridge().inspect(target, false, experimentalLegacy = true) {}.fields["Current user"])
        phone.legacyUserReport = "mCurrentUser=10"
        phone.switchUser = true
        assertThrows(SessionLost::class.java) {
            runBlocking { phone.bridge().inspect(target, false, experimentalLegacy = true) {} }
        }
        phone.api = "24"
        phone.switchUser = false
        phone.commands.clear()
        assertNull(phone.bridge().inspect(target, false, experimentalLegacy = true) {}.fields["Current user"])
        assertFalse(phone.commands.any { "activities" in it })
    }

    @Test fun onlyExplicitUnambiguousLegacyProfileAndPrimaryMountAreAccepted() = runBlocking {
        var activity = ""
        var state = "User state[attributes:{id=0, currentUser=true, accessibilityEnabled=false}"
        var max = 1
        var users = "Users:\r\n\tUserInfo{0:Owner:13} running\r\n"
        var mount = """
            mVolumes:
              StorageVolume:
                  mStorageId=65537 mPath=/storage/sdcard mDescriptionId=17040807
                  mPrimary=true mRemovable=false mEmulated=false
                  mOwner=null mUuid=0000-0000
                  mUserLabel=SDCARD mState=mounted
                Current state: mounted
        """.trimIndent()
        suspend fun shell(args: List<String>) = Reply(0, when (args.joinToString(" ")) {
            "am get-current-user" -> "usage: am"
            "dumpsys activity activities" -> activity
            "dumpsys accessibility" -> state
            "realpath '/sdcard'" -> "/storage/sdcard"
            "pm get-max-users" -> "Maximum supported users: $max"
            "pm list users" -> users
            "dumpsys mount" -> mount
            else -> error("Unexpected query")
        }, "")
        assertNull(readCurrentUser(false, ::shell))
        assertEquals(0, readCurrentUser(true, ::shell))
        activity = "mCurrentUser=10\nmCurrentUser=11"
        assertNull(readCurrentUser(true, ::shell))
        activity = ""
        state += "\n" + state.replace("id=0", "id=10")
        assertNull(readCurrentUser(true, ::shell))
        assertEquals("/storage/sdcard", legacyPrimary(22, ::shell))
        max = 2
        assertNull(legacyPrimary(22, ::shell))
        max = 1
        val original = users
        users += "UserInfo{10:Work:30} running"
        assertNull(legacyPrimary(22, ::shell))
        users = original
        mount = mount.replace("mState=mounted", "mState=removed")
        assertNull(legacyPrimary(22, ::shell))
    }

    @Test fun canonicalPathFallbackIsOptInAndPreservesTheReportedPath() = runBlocking {
        val calls = mutableListOf<List<String>>()
        suspend fun shell(args: List<String>): Reply {
            calls += args
            return if (args.first() == "realpath") Reply(127, "", "not found")
                else Reply(0, "/outside", "")
        }
        assertThrows(AdbFailure::class.java) {
            runBlocking { resolveDevicePath("'/expected'", false, ::shell) }
        }
        assertEquals(listOf(listOf("realpath", "'/expected'")), calls)
        assertEquals("/outside", resolveDevicePath("'/expected'", true, ::shell))
        assertEquals(listOf("readlink", "-f", "'/expected'"), calls.last())
    }

    @Test fun nonRootInspectionIsAlwaysBoundAndDoesNotPrompt() = runBlocking {
        val phone = Phone()
        val progress = mutableListOf<ProbeProgress>()
        val info = phone.bridge().inspect(target, false, progress = progress::add)
        assertEquals(RootState.UNCHECKED, info.root)
        assertFalse(phone.commands.any { "-c" in it })
        assertEquals("50%", info.fields["Battery"])
        assertEquals("8000 KiB", info.fields["Available data storage"])
        assertEquals("12345 KiB", info.fields["RAM"])
        assertEquals("10", info.fields["Visible user IDs"])
        assertNull(info.fields["Android"])
        assertEquals(2, info.packageCount)
        assertTrue(info.warnings.isNotEmpty())
        assertFalse(info.report().contains(target.serial))
        assertEquals((0..6).toList(), progress.map { it.completed })
        for (pref in listOf(true, false)) {
            val features = info.capabilities(pref)
            assertFalse(features.any { it.restore.availability == Availability.AVAILABLE })
            assertEquals(Access.ROOT, features.single { it.name == "Private app data" }.backup.method)
            assertFalse(features.any { it.backup.method == Access.ROOT && it.backup.availability == Availability.AVAILABLE })
        }
    }

    @Test fun consentScopesRootProbeAndDenialIsNeverRetried() = runBlocking {
        val phone = Phone()
        val result = phone.bridge().inspect(target, true) {}
        assertEquals(RootState.DENIED, result.root)
        assertEquals(1, phone.commands.count { "-c" in it })
        assertEquals(RootState.AVAILABLE, classifyRoot(Reply(0, "uid=0(root) gid=0(root)", "")))
        assertEquals(RootState.UNAVAILABLE, classifyRoot(Reply(0, "uid=1000", "")))
        phone.uid = "0"
        assertEquals(RootState.SHELL, phone.bridge().inspect(target, false) {}.root)
    }

    @Test fun refusesStaleIdentityAndChangedProfile() {
        val phone = Phone()
        phone.serial = "FIRST"
        assertThrows(SessionLost::class.java) { runBlocking { phone.bridge().inspect(target, true) {} } }
        assertFalse(phone.commands.any { "shell" in it })
        phone.serial = target.serial
        phone.switchUser = true
        assertThrows(SessionLost::class.java) { runBlocking { phone.bridge().inspect(target, false) {} } }
        phone.inventory = "FIRST device transport_id:1\nSECOND unauthorized transport_id:17"
        phone.commands.clear()
        assertThrows(SessionLost::class.java) { runBlocking { phone.bridge().inspect(target, true) {} } }
        assertEquals(listOf(listOf("devices", "-l")), phone.commands)
    }

    @Test fun invalidBatteryOutputDoesNotProducePercentage() {
        for (value in listOf("level: 10", "level: 300\nscale: 100", "level: 0\nscale: 0"))
            assertNull(batteryPercent(value))
    }

    @Test fun handlesMissingRootAndTimedOutApproval() = runBlocking {
        val phone = Phone()
        phone.suLookup = Reply(1, "", "")
        assertEquals(RootState.UNAVAILABLE, phone.bridge().inspect(target, true) {}.root)
        assertFalse(phone.commands.any { "-c" in it })
        phone.suLookup = Reply(0, "/system/bin/su", "")
        phone.rootTimesOut = true
        val info = phone.bridge().inspect(target, true) {}
        assertEquals(RootState.UNKNOWN, info.root)
        assertTrue(info.warnings.any { it.contains("timed out") })
    }

    @Test fun unknownProfileSuppressesScopedProbesAndMalformedInventoryStaysUnknown() = runBlocking {
        val phone = Phone()
        phone.user = "unavailable"
        val info = phone.bridge().inspect(target, true) {}
        assertNull(info.packageCount)
        assertEquals(RootState.UNKNOWN, info.root)
        assertFalse(phone.commands.any { "--user" in it || "-c" in it })
        assertNull(parsePackageCount(Reply(0, "package:example.valid\nunexpected row", "")))
        assertEquals(0, parsePackageCount(Reply(0, "", "")))
    }
}
