package dev.mutakt.jvm

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

internal const val DIAGNOSTIC_ATTEMPT_BYTES = 64 * 1024
internal const val FAILURE_LOG_BYTES = 1024 * 1024
internal const val CRASH_LOG_LIMIT = 16

internal fun crashLogDirectory(work: File): Path = File(work, "crashes").toPath()

internal fun crashLogCollision(work: File, files: Collection<File>): File? {
    val dir = crashLogDirectory(work).toFile().canonicalFile.toPath()
    return files.firstOrNull { it.canonicalFile.toPath().startsWith(dir) }
}

internal fun isCrashLogDirectory(dir: Path): Boolean {
    if (!Files.exists(dir, NOFOLLOW_LINKS)) return false
    val attrs = Files.readAttributes(dir, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    return attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther
}

/** Only mutakt's conventional digest filenames in its own temporary directory. Never descend into a link or junction. */
internal fun clearCrashLogs(work: File) {
    val dir = crashLogDirectory(work)
    if (!isCrashLogDirectory(dir)) return
    Files.newDirectoryStream(dir, "*.log").use { entries ->
        for (entry in entries) {
            if (CRASH_NAME.matches(entry.fileName.toString()) && Files.isRegularFile(entry, NOFOLLOW_LINKS)) Files.delete(entry)
        }
    }
}

private val CRASH_NAME = Regex("[0-9a-f]{64}\\.log")
