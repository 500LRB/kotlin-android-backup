package local.androidbackup.adb

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit

open class AdbFailure(message: String) : Exception(message)
class CommandTimeout : AdbFailure("ADB timed out. Check the device and its authorization dialog.")
class SessionLost : AdbFailure("The selected connection changed. Refresh and select the device again.")
class OutputLimitExceeded : AdbFailure("ADB output exceeded the inspection limit.")

data class Reply(val exit: Int, val out: String, val err: String) {
    fun checked(): String {
        if (exit == 0) return out.trim()
        throw AdbFailure(when {
            err.contains("unauthorized", true) -> "Unlock the device and approve the debugging dialog."
            err.contains("offline", true) || err.contains("not found", true) -> "The device is offline or disconnected. Refresh the device list."
            err.contains("no permissions", true) -> "USB access was denied. Check Android udev rules and reconnect."
            err.contains("permission denied", true) -> "Permission denied. Check executable and device permissions."
            err.contains("daemon", true) || err.contains("server", true) -> "ADB server unavailable. Check the local ADB server, its key directory, and port 5037."
            else -> "ADB exited with code $exit. Check the connection and Platform Tools version."
        })
    }
}

fun interface CommandRunner {
    suspend fun execute(request: Command): Reply
}

// A pairing secret is stdin only. Neither diagnostic output nor toString includes command data.
class Command(val executable: Path, val args: List<String>, val input: String? = null, val timeoutMs: Long = 8_000,
              val transfer: FileTransfer? = null, val stdoutLimit: Int? = null, val strictStdoutUtf8: Boolean = false)

data class FileTransfer(val file: Path, val expectedBytes: Long, val trailer: String? = null, val progress: (Long) -> Unit) {
    constructor(file: Path, expectedBytes: Long, progress: (Long) -> Unit) : this(file, expectedBytes, null, progress)
}

class HostRunner(private val streamLimit: Int = 512 * 1024) : CommandRunner {
    private val permits = Semaphore(4)

    override suspend fun execute(request: Command): Reply = permits.withPermit {
        withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(request.timeoutMs) { runProcess(request) } ?: throw CommandTimeout()
            } catch (failure: IOException) {
                throw AdbFailure("Unable to run ADB. Check the executable path and host permissions.")
            }
        }
    }

    private suspend fun runProcess(request: Command): Reply = coroutineScope {
        val process = ProcessBuilder(listOf(request.executable.toString()) + request.args).start()
        try {
            val stdout = async(Dispatchers.IO) { if (request.transfer == null) {
                drain(process.inputStream, request.stdoutLimit ?: streamLimit, request.strictStdoutUtf8)
            } else {
                val transfer = request.transfer
                java.nio.file.Files.newOutputStream(transfer.file).use { sink ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (total < transfer.expectedBytes) {
                        val n = process.inputStream.read(buffer, 0, minOf(buffer.size.toLong(), transfer.expectedBytes - total).toInt())
                        if (n < 0) break
                        total += n
                        sink.write(buffer, 0, n)
                        transfer.progress(total)
                    }
                    // exec-out does not reliably propagate remote exit codes.
                    val marker = transfer.trailer.orEmpty().encodeToByteArray()
                    if (total != transfer.expectedBytes || !process.inputStream.readNBytes(marker.size).contentEquals(marker) ||
                        process.inputStream.read() != -1) throw AdbFailure("Incomplete, changed or oversized ADB stream.")
                }
                ""
            } }
            val stderr = async(Dispatchers.IO) { drain(process.errorStream, streamLimit) }
            val stdin = async(Dispatchers.IO) {
                process.outputStream.use { if (request.input != null) it.write(request.input.toByteArray(Charsets.UTF_8)) }
            }
            while (!process.waitFor(40, TimeUnit.MILLISECONDS)) currentCoroutineContext().ensureActive()
            val output = stdout.await()
            val errors = stderr.await()
            stdin.await()
            if (output == null || errors == null) throw OutputLimitExceeded()
            Reply(process.exitValue(), output, errors)
        } finally {
            // Kill only this client. The shared ADB server may also be serving other tools.
            if (process.isAlive) process.destroyForcibly()
            process.inputStream.close()
            process.errorStream.close()
        }
    }

    private fun drain(stream: InputStream, limit: Int, strictUtf8: Boolean = false): String? = stream.use {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var overflow = false
        while (true) {
            val count = it.read(buffer)
            if (count == -1) break
            val keep = count.coerceAtMost(limit - bytes.size())
            bytes.write(buffer, 0, keep)
            if (count > keep) overflow = true
        }
        if (overflow) null else if (!strictUtf8) bytes.toString(Charsets.UTF_8) else try {
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw AdbFailure("ADB returned an invalid UTF-8 file listing.")
        }
    }
}
