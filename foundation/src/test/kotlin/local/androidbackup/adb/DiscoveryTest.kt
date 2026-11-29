package local.androidbackup.adb

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Path

class DiscoveryTest {
    private val home = Path.of("test locations").toAbsolutePath()
    private val sdk = home.resolve("SDK")
    private val bin = home.resolve("bin")
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val executable = if (windows) "adb.exe" else "adb"
    private val locations = Locations(windows, home, home.resolve("managed"), mapOf("PATH" to bin.toString(), "ANDROID_HOME" to sdk.toString()))
    private val good = Reply(0, "Android Debug Bridge version 1.0.41\nVersion 37.0.3-build\n", "")

    @Test fun triesNextCandidateWhenPathVersionIsTooOld() = runBlocking {
        val tried = mutableListOf<Path>()
        val discovery = Discovery(locations, { command ->
            tried += listOf(command.executable)
            assertEquals(listOf("version"), command.args)
            if (command.executable == bin.resolve(executable)) Reply(0, "Android Debug Bridge version 1.0.39", "") else good
        }, { true })
        assertEquals("37.0.3-build", discovery.find("").revision)
        assertEquals(listOf(bin.resolve(executable), sdk.resolve("platform-tools").resolve(executable)), tried)
    }

    @Test fun invalidExplicitChoiceNeverFallsBack() {
        val discovery = Discovery(locations, { fail("Should never execute"); good }, { false })
        for (path in listOf(home.resolve("missing").toString(), "relative", "\u0000")) {
            assertThrows(AdbFailure::class.java) { runBlocking { discovery.find(path) } }
        }
    }

    @Test fun invalidOutputAndExitCodeCannotValidate() {
        for (reply in listOf(Reply(0, "some other program", ""), good.copy(exit = 1))) {
            assertThrows(AdbFailure::class.java) { runBlocking { Discovery(locations, { reply }, { true }).find("") } }
        }
    }

    @Test fun windowsLayoutAndManagedFallbackUseNativeExecutableName() {
        val locations = Locations(true, home, home.resolve("managed"), mapOf("PATH" to "$bin;.;", "LOCALAPPDATA" to home.toString()))
        val paths = locations.candidates(null)
        assertEquals(bin.resolve("adb.exe"), paths.first())
        assertTrue(home.resolve("Android/Sdk/platform-tools/adb.exe") in paths)
        assertEquals(home.resolve("managed/adb.exe"), paths.last())
        assertTrue(paths.all(Path::isAbsolute))
    }
}
