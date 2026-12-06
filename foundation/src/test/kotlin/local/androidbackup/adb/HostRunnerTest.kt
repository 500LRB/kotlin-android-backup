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

    @Test fun binaryTransferPreservesBytesAndEnforcesReviewedLimit() = runBlocking {
        val path = files.newFile().toPath()
        val sizes = mutableListOf<Long>()
        val command = Command(java,args("binary"),transfer=FileTransfer(path,4,sizes::add))
        runner.execute(command).checked()
        assertArrayEquals(byteArrayOf(0,-1,10,0),Files.readAllBytes(path))
        assertEquals(4L,sizes.last())
        val overflow = Command(java,args("binary"),transfer=FileTransfer(path,3){})
        assertTrue(runCatching { runner.execute(overflow) }.exceptionOrNull() is AdbFailure)
    }

    @Test fun excessOnBothPipesDrainsWithoutDeadlock() {
        val error = assertThrows(AdbFailure::class.java) { runBlocking { runner.execute(Command(java, args("flood"))) } }
        assertTrue(error.message!!.contains("limit"))
    }

    @Test fun listingLimitIsScopedToStdoutAndFailsWithoutTruncating() = runBlocking {
        val host = HostRunner()
        assertTrue(runCatching { host.execute(Command(java, args("listing"))) }.exceptionOrNull() is OutputLimitExceeded)
        val listed = host.execute(Command(java, args("listing"), stdoutLimit = 2 * 1024 * 1024, strictStdoutUtf8 = true)).out
        assertEquals(12_000, listed.count { it == '\u0000' })
        assertTrue(listed.endsWith("11999.jpg\u0000"))
        assertTrue(runCatching { runner.execute(Command(java, args("flood"), stdoutLimit = 1024 * 1024)) }.exceptionOrNull() is OutputLimitExceeded)
    }

    @Test fun commandStdinCanCarryAScriptLargerThanThePipeBuffer() = runBlocking {
        val input = "stat -c '%s %Y' \"\$p\"\n".repeat(6000)
        val reply = HostRunner().execute(Command(java, args("stdin"), input = input))
        assertEquals(input, reply.out)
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
