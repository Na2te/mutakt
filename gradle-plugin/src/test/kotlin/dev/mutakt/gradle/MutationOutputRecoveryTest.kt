package dev.mutakt.gradle

import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ

class MutationOutputRecoveryTest {
    private fun outputs(dir: File, folder: String = "out"): MutationOutputs {
        val destination = File(dir, folder)
        val work = File(dir, "work").apply { mkdirs() }
        return MutationOutputs(":mutate", dir, destination, work, File(destination, "report.tsv"),
            File(destination, "reason.txt"), File(destination, "metadata.tsv"), File(dir, "receipt")).apply {
            workingReport.writeText("result")
            workingMetadata.writeText("key\tvalue\nstatus\tcompleted\n")
        }
    }

    @Test
    fun relocationToleratesMissingFilesFromThePreviousRun(@TempDir dir: File) {
        val first = outputs(dir)
        first.workingReason.writeText("disabled")
        first.publish()
        assertTrue(File(dir, "out/metadata.tsv").delete())
        assertTrue(File(dir, "out/report.tsv").delete())

        outputs(dir, "new").withdraw(emptyList())
        assertFalse(File(dir, "out/reason.txt").exists())
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun losingTheLockWithdrawsTheMarkerEvenIfTheReportIsLocked(@TempDir dir: File) {
        val task = outputs(dir)
        val report = File(dir, "out/report.tsv")
        val marker = File(dir, "out/metadata.tsv")
        var lock: FileChannel? = null
        try {
            assertThrows(IOException::class.java) {
                task.publishWhile {
                    if (!marker.exists()) return@publishWhile true
                    lock = FileChannel.open(report.toPath(), READ, NOSHARE_DELETE)
                    false
                }
            }
            assertFalse(marker.exists())
            assertEquals("result", report.readText())
        } finally {
            lock?.close()
        }
    }

    @Test
    fun aRelativeInputCannotValidateAReceiptEvenWhenItsBytesMatch(@TempDir dir: File) {
        // Resolve an existing file against the process working directory, as the reader would.
        val relative = Files.createTempFile(File(".").toPath(), "mutakt-input-", ".jar")
        try {
            val input = relative.toFile()
            assertFalse(input.isAbsolute)
            input.writeText("stable")
            val task = outputs(dir)
            task.publish(mapOf(input.path to digest(input)))
            assertFalse(task.nestedInputsUnchanged())
        } finally {
            Files.deleteIfExists(relative)
        }
    }
}
