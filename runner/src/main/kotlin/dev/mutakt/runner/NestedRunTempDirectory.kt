package dev.mutakt.runner

import java.io.File
import java.nio.file.Files

/** The nested Test uses the runner's prepared directory unless its final JVM options select a different parent. */
internal class NestedRunTempDirectory private constructor(val directory: File, private val owner: RunTempDirectories?) : AutoCloseable {
    fun matches(args: List<String>, workingDir: File): Boolean = configuredDirectory(args, workingDir) == directory.absoluteFile.normalize()

    override fun close() {
        owner?.release(directory.toPath())
    }

    companion object {
        @JvmStatic
        fun open(args: List<String>, workingDir: File, prepared: File): NestedRunTempDirectory {
            val base = configuredDirectory(args, workingDir)
            if (base == null || base == prepared.parentFile || !nativeCharset.newEncoder().canEncode(base.path)) {
                return NestedRunTempDirectory(prepared, null)
            }
            val path = base.toPath()
            if (!Files.isDirectory(path)) Files.createDirectories(path)
            val owner = RunTempDirectories(path)
            owner.reclaimAbandoned()
            return NestedRunTempDirectory(owner.create().toFile(), owner)
        }

        private fun configuredDirectory(args: List<String>, workingDir: File): File? = expandJavaArgumentFiles(args, workingDir)
            .lastOrNull { it.startsWith("-Djava.io.tmpdir=") }?.substringAfter('=')?.let { workingDir.resolve(it).absoluteFile.normalize() }
    }
}
