package dev.mutakt.gradle

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TestEngineDiscoveryTest {
    private val provider = "example.TestEngine"

    @Test
    fun `directory providers ignore whitespace and comments`(@TempDir dir: File) {
        assertFalse(hasTestEngine(dir))
        val service = File(dir, TEST_ENGINE_SERVICE)
        service.parentFile.mkdirs()
        service.writeText("  # $provider\r\n\t \r\n")
        assertFalse(hasTestEngine(dir))
        service.appendText("  $provider \t # custom engine")
        assertTrue(hasTestEngine(dir))
        assertTrue(service.inputStream().hasEngineProvider { it == provider })
        assertFalse(service.inputStream().hasEngineProvider { it == "other.Engine" })
    }

    @Test
    fun `archives need a provider regardless of file name`(@TempDir dir: File) {
        val file = File(dir, "runtime")
        fun write(entry: String, content: String) {
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry(entry))
                it.write(content.toByteArray())
            }
        }
        assertFalse(hasTestEngine(file))
        file.writeText("version https://git-lfs.github.com/spec/v1")
        assertFalse(hasTestEngine(file))
        write("META-INF/services/other", provider)
        assertFalse(hasTestEngine(file))
        write(TEST_ENGINE_SERVICE, "")
        assertFalse(hasTestEngine(file))
        write(TEST_ENGINE_SERVICE, "\n # $provider")
        assertFalse(hasTestEngine(file))
        write(TEST_ENGINE_SERVICE, "\n# disabled\n$provider")
        assertTrue(hasTestEngine(file))
    }
}
