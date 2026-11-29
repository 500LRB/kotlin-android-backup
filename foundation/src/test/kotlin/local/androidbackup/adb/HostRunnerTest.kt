package local.androidbackup.adb

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class HostRunnerTest {
    @get:Rule val files = TemporaryFolder()
    private val runner = HostRunner(4096)
    private val java = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
    private fun args(vararg values: String): List<String> {
        val fixture = ProcessFixture::class.java
        return listOf("-cp", Path.of(fixture.protectionDomain.codeSource.location.toURI()).toString(), fixture.name) + values
    }

    @Test fun structuredArgumentsAndBothStreamsPreserveExitStatus() = runBlocking {
        val literal = "a path with spaces & shell metacharacters |"
        val reply = runner.execute(Command(java, args("echo", literal)))
        assertEquals(literal, reply.out)
        assertTrue(reply.err.endsWith("fixture error"))
        assertEquals(9, reply.exit)
    }

    @Test fun excessOnBothPipesDrainsWithoutDeadlock() {
        val error = assertThrows(AdbFailure::class.java) { runBlocking { runner.execute(Command(java, args("flood"))) } }
        assertTrue(error.message!!.contains("limit"))
    }

    @Test fun timeoutTerminatesTheClient() = runBlocking {
        val pidFile = files.root.toPath().resolve("pid")
        val failure = runCatching { runner.execute(Command(java, args("wait", pidFile.toString()), timeoutMs = 1500)) }.exceptionOrNull()
        assertTrue(failure is CommandTimeout)
        awaitExit(Files.readString(pidFile).toLong())
    }

    @Test fun callerCancellationTerminatesTheClient() = runBlocking {
        val pidFile = files.root.toPath().resolve("pid")
        val job = launch { runner.execute(Command(java, args("wait", pidFile.toString()), timeoutMs = 30_000)) }
        val pid = withTimeout(5000) {
            var value: Long? = null
            while (value == null) {
                delay(25)
                value = if (Files.exists(pidFile)) Files.readString(pidFile).toLongOrNull() else null
            }
            value
        }
        job.cancelAndJoin()
        awaitExit(pid)
    }

    private suspend fun awaitExit(pid: Long) {
        withTimeout(3000) {
            while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) delay(25)
        }
    }
}
