package local.androidbackup.adb

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ManagedToolsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val destination get() = tmp.root.toPath().resolve("managed")

    private fun archive(extra: String? = null): Pair<ToolsArchive, ByteArray> {
        val spec = toolsArchive(false)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (name in spec.files + listOfNotNull(extra)) {
                zip.putNextEntry(ZipEntry("platform-tools/$name"))
                zip.write(1)
                zip.closeEntry()
            }
        }
        val data = out.toByteArray()
        return spec.copy(size = data.size, sha256 = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(data))) to data
    }

    @Test fun onlyVerifiedStagedFilesPublishAndExistingInstallIsNeverReplaced() = runBlocking {
        val (spec, data) = archive("fastboot")
        val progress = mutableListOf<ToolsProgress>()
        suspend fun install() = installArchive(destination, spec, data.inputStream(), progress::add) {
            assertTrue(Files.isRegularFile(it))
            assertFalse(Files.exists(it.resolveSibling("fastboot")))
        }
        val exe = install()
        assertTrue(Files.isRegularFile(exe))
        assertEquals(setOf("Downloading", "Extracting"), progress.map { it.phase }.toSet())
        Files.writeString(exe, "existing")
        assertTrue(runCatching { install() }.isFailure)
        assertEquals("existing", Files.readString(exe))
    }

    @Test fun rejectsDamageTraversalAndInvalidBinaryBeforePublication() = runBlocking {
        for (extra in listOf("../escape", "/absolute", "dir\\escape", "C:drive", null)) {
            val (spec, data) = archive(extra)
            var validated = false
            suspend fun install() = installArchive(destination, spec, data.inputStream(), {}) {
                validated = true
                error("Bad executable")
            }
            assertTrue(runCatching { install() }.isFailure)
            assertEquals(extra == null, validated)
            data[0] = 0
            validated = false
            assertTrue(runCatching { install() }.isFailure)
            assertFalse(validated)
            assertEquals(0, tmp.root.listFiles()!!.size)
        }
    }

    // Optional offline check of pinned upstream archives. Never execute a Windows binary on Linux.
    @Test fun checkOfficialDownloadsWhenProvided() = runBlocking {
        val folder = System.getenv("ANDROID_BACKUP_TOOLS_FIXTURES") ?: return@runBlocking
        for (windows in listOf(false, true)) {
            val archive = toolsArchive(windows)
            val zip = Path.of(folder).resolve(archive.url.substringAfterLast('/'))
            Files.newInputStream(zip).use { input ->
                val tool = installArchive(destination.resolve(windows.toString()), archive, input, {}) {
                    if (!windows && System.getProperty("os.name") == "Linux") {
                        val result = HostRunner().execute(Command(it, listOf("version"))).checked()
                        assertTrue(result.contains("37.0.3"))
                    }
                }
                assertTrue(Files.size(tool) > 0)
            }
        }
    }
}
