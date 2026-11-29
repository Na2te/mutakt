package dev.mutakt.gradle

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Properties

/** Each fork has its own record. A stopped fork or two versions of one input make the verdict ineligible for reuse. */
internal class NestedInputRecords(work: File) : AutoCloseable {
    private val staging = lazy { Files.createTempDirectory(work.toPath(), "nested-inputs-").toFile() }
    val directory: File get() = staging.value

    fun merge(): Map<String, String>? {
        val files = directory.listFiles()?.takeIf { it.isNotEmpty() } ?: return null
        val inputs = mutableMapOf<String, String>()
        for (file in files) {
            val record = Properties()
            try {
                file.inputStream().use(record::load)
            } catch (_: IOException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (record.remove("") != "1") return null
            for (path in record.stringPropertyNames()) {
                val digest = record.getProperty(path)
                val previous = inputs.put(path, digest)
                if (digest.length != 64 || !File(path).isAbsolute || (previous != null && previous != digest)) return null
            }
        }
        return inputs
    }

    override fun close() {
        if (staging.isInitialized()) {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }
}
