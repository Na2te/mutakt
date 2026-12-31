package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.io.IOException
import java.util.Properties

class MutationOutputsTest {
    @Test
    fun `a report created while staging metadata is not overwritten`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdir() }
        val report = File(dir, "report.tsv")
        val marker = object : File(dir, "run-metadata.tsv") {
            override fun toPath(): Path {
                // The report path was free when staging began.
                if (!report.exists()) report.writeText("another writer")
                return super.toPath()
            }
        }
        val outputs = MutationOutputs(":mutate", dir, dir, work, report, File(dir, "reason"), marker, File(dir, "receipt"))
        outputs.workingReport.writeText("ours")
        outputs.workingMetadata.writeText("marker")

        val error = assertThrows(GradleException::class.java) { outputs.publish() }
        assertTrue("output appeared" in error.message.orEmpty())
        assertEquals("another writer", report.readText())
        assertFalse(marker.exists())
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    @Test
    fun `a rollback error preserves the publication failure and cleanup continues`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdir() }
        val report = File(dir, "report.tsv")
        val denied = SecurityException("cannot inspect published reason")
        val reason = object : File(dir, "not-judged.txt") {
            override fun toPath(): Path = if (isFile) throw denied else super.toPath()
        }
        val interrupted = IOException("metadata unavailable")
        val marker = object : File(dir, "run-metadata.tsv") {
            override fun toPath(): Path = if (reason.isFile) throw interrupted else super.toPath()
        }
        val outputs = MutationOutputs(":mutate", dir, dir, work, report, reason, marker, File(dir, "receipt"))
        outputs.workingReport.writeText("results")
        outputs.workingReason.writeText("no tests")
        outputs.workingMetadata.writeText("marker")

        val failure = assertThrows(IOException::class.java) { outputs.publish() }
        assertSame(interrupted, failure)
        assertSame(denied, failure.suppressed.single())
        assertFalse(report.exists() || marker.exists())
        assertEquals("no tests", reason.readText())
        assertFalse(dir.listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    @Test
    fun `failed publication removes only the files still owned by that run`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdir() }
        val defaults = File(dir, "results")
        val report = File(defaults, "report.tsv")
        val reason = File(defaults, "not-judged.txt")
        val failures = File(defaults, "failures.tsv")
        val marker = object : File(defaults, "run-metadata.tsv") {
            override fun toPath(): Path {
                val path = super.toPath()
                // Interleave another writer after the artifacts move but before the marker can commit.
                if (failures.isFile && !Files.exists(path)) {
                    report.writeText("replacement")
                    Files.delete(failures.toPath())
                    Files.createDirectory(failures.toPath())
                    Files.createDirectory(path)
                    Files.writeString(path.resolve("keep"), "other output")
                }
                return path
            }
        }
        val outputs = MutationOutputs(":mutate", dir, defaults, work, report, reason, marker, File(dir, "receipt"))
        outputs.workingReport.writeText("original")
        outputs.workingReason.writeText("no tests")
        stageFailures(outputs, "diagnostics")
        outputs.workingMetadata.writeText("marker")

        val failure = assertThrows(GradleException::class.java) { outputs.publish() }
        assertTrue("output appeared" in failure.message.orEmpty())
        assertTrue(failure.suppressed.isEmpty())
        assertFalse(reason.exists())
        assertTrue(failures.isDirectory)
        assertTrue(report.isFile, "rollback removed the replacement report")
        assertEquals("replacement", report.readText())
        assertEquals("other output", File(marker, "keep").readText())
        assertFalse(defaults.listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    private fun stageFailures(outputs: MutationOutputs, text: String) {
        val bytes = text.toByteArray()
        outputs.workingFailures.writeBytes(bytes)
        outputs.workingFailureChecksum.writeBytes(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    @Test
    fun `an oversized staged failure log never reaches published outputs`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val defaults = File(dir, "out")
        val report = File(defaults, "report.tsv")
        val marker = File(defaults, "run-metadata.tsv")
        val outputs = MutationOutputs(":mutate", dir, defaults, work, report, File(defaults, "reason"), marker, File(dir, "receipt"))
        outputs.workingReport.writeText("report")
        outputs.workingFailures.writeBytes(ByteArray(1_048_577))
        outputs.workingMetadata.writeText("marker")
        val failure = assertThrows(GradleException::class.java) { outputs.publish() }
        assertTrue("exceeds 1048576 bytes" in failure.message.orEmpty())
        assertTrue(defaults.listFiles().orEmpty().isEmpty())
        outputs.workingFailures.writeText("small but foreign")
        assertThrows(GradleException::class.java) { outputs.publish() }
        stageFailures(outputs, "recorded")
        outputs.workingFailures.writeText("replaced")
        assertThrows(GradleException::class.java) { outputs.publish() }
        assertEquals("replaced", outputs.workingFailures.readText())
        assertTrue(outputs.workingFailures.delete())
        assertThrows(GradleException::class.java) { outputs.publish() }
        assertTrue(defaults.listFiles().orEmpty().isEmpty())

        val atLimit = "a".repeat(1_048_576)
        stageFailures(outputs, atLimit)
        outputs.publish()
        assertEquals(atLimit, File(defaults, "failures.tsv").readText())
    }

    @Test
    fun `withdrawal clears crash logs from the previous run and leaves unrelated logs`(@TempDir dir: File) {
        val work = File(dir, "work")
        val crashes = File(work, "crashes").apply { mkdirs() }
        val crash = File(crashes, "a".repeat(64) + ".log").apply { writeText("crash") }
        val other = File(crashes, "notes.log").apply { writeText("keep") }
        val outputs = MutationOutputs(":mutate", dir, dir, work, File(dir, "report.tsv"),
            File(dir, "reason"), File(dir, "run-metadata.tsv"), File(dir, "receipt"))
        outputs.withdraw(emptyList())
        assertFalse(crash.exists())
        assertEquals("keep", other.readText())
    }

    @Test
    fun `matching report bytes at a different path do not transfer ownership`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val original = File(dir, "report.tsv")
        val copy = File(dir, "copy.tsv")
        val marker = File(dir, "run-metadata.tsv")
        fun outputs(report: File) = MutationOutputs(":mutate", dir, dir, work, report,
            File(dir, "reason"), marker, File(dir, "receipt"))
        val task = outputs(original)
        task.workingReport.writeText("same content")
        val incomplete = "key\tvalue\nstatus\tcompleted"
        task.workingMetadata.writeText(incomplete)
        task.publish()
        assertEquals(incomplete, marker.readText())
        assertTrue(task.usesPreviousPaths())
        original.copyTo(copy)
        assertFalse(outputs(copy).usesPreviousPaths())
        assertThrows(GradleException::class.java) { outputs(copy).withdraw(emptyList()) }
        assertEquals("same content", original.readText())
        assertEquals("same content", copy.readText())
    }

    @Test
    fun `cached metadata from a different set of output roles must be left untouched`(@TempDir dir: File) {
        val marker = File(dir, "run-metadata.tsv")
        val outputs = MutationOutputs(":mutate", dir, dir, File(dir, "work"), File(dir, "report.tsv"),
            File(dir, "reason.txt"), marker, File(dir, "receipt"))
        // A cached marker can come from a producer with a different number of optional outputs.
        fun metadata(roles: Int): String {
            val prefix = "key\tvalue\nschema\t1\ntask\t:mutate\nstatus\tnot_judged\noutput_fingerprints\t" + "- ".repeat(roles)
            val value = ":mutate\u0000run metadata\u0000${marker.canonicalPath}\u0000$prefix"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            return prefix + java.util.HexFormat.of().formatHex(digest) + "\n"
        }

        marker.writeText(metadata(3))
        outputs.checkDestinations(emptyList())
        for (roles in listOf(2, 4)) {
            val text = metadata(roles)
            marker.writeText(text)
            assertThrows(GradleException::class.java) { outputs.checkDestinations(emptyList()) }
            assertEquals(text, marker.readText())
        }
    }

    @Test
    fun `cached ownership binds the complete generation to task roles locations and contents`(@TempDir dir: File) {
        val project = File(dir, "project")
        val work = File(project, "work").apply { mkdirs() }
        val outside = File(dir, "private-directory")
        val marker = File(outside, "custom-data.tsv")
        val report = File(outside, "report.tsv")
        val reason = File(outside, "reason.txt")
        val log = File(outside, "log.tsv")
        val receipt = File(project, ".gradle/receipt")
        fun outputs(task: String = ":mutate", target: File = log, movement: File = marker) =
            MutationOutputs(task, project, project, work, report, reason, movement, receipt, target)
        fun publish(withFailures: Boolean) {
            val output = outputs()
            output.withdraw(emptyList())
            output.workingReport.writeText(if (withFailures) "report A" else "report B")
            if (withFailures) stageFailures(output, "structured A") else output.workingReason.writeText("disabled")
            output.workingMetadata.writeText(renderRunMetadata(listOf("schema" to "1", "task" to ":mutate",
                "status" to if (withFailures) "completed" else "not_judged")))
            output.publish()
        }
        publish(true)
        val original = listOf(marker, report, log).associateWith { it.readBytes() }
        val metadata = marker.readText()
        assertFalse("private-directory" in metadata)
        assertTrue(metadata.lineSequence().single { it.startsWith("output_fingerprints\t") }.substringAfter('\t').length <= METADATA_VALUE_LIMIT)
        publish(false)
        assertTrue(reason.delete())
        original.forEach { (file, bytes) -> file.writeBytes(bytes) }
        outputs().checkDestinations(emptyList())
        log.writeText("foreign")
        assertThrows(GradleException::class.java) { outputs().withdraw(emptyList()) }
        assertEquals("foreign", log.readText())
        log.writeBytes(original.getValue(log))
        assertThrows(GradleException::class.java) { outputs(task = ":other").withdraw(emptyList()) }
        val elsewhere = File(outside, "elsewhere").apply { writeBytes(original.getValue(log)) }
        assertThrows(GradleException::class.java) { outputs(target = elsewhere).withdraw(emptyList()) }
        assertArrayEquals(original.getValue(log), elsewhere.readBytes())
        val movedMarker = File(outside, "marker-copy").apply { writeBytes(original.getValue(marker)) }
        assertThrows(GradleException::class.java) { outputs(movement = movedMarker).withdraw(emptyList()) }
        assertArrayEquals(original.getValue(marker), movedMarker.readBytes())
        // A's checksum verifies the old file at its owned path even though the private receipt is still B's.
        assertTrue(elsewhere.delete())
        assertFalse(outputs(target = elsewhere).usesPreviousPaths())
        outputs(target = elsewhere).withdraw(emptyList())
        assertFalse(marker.exists() || report.exists() || log.exists() || elsewhere.exists())
    }

    @Test
    fun `failure logs preserve foreign files and cannot collide with inputs or working files`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val report = File(dir, "report.tsv")
        val marker = File(dir, "metadata.tsv")
        val failureLog = File(dir, "failures.tsv")
        fun outputs(log: File) = MutationOutputs(":mutate", dir, dir, work, report, File(dir, "reason"), marker, File(dir, "receipt"), log)
        marker.writeText("key\tvalue\nschema\t1\ntask\t:mutate\nstatus\tcompleted\n")
        failureLog.writeText("foreign file")
        assertThrows(GradleException::class.java) { outputs(failureLog).withdraw(emptyList()) }
        assertEquals("foreign file", failureLog.readText())
        assertTrue(marker.delete())
        assertTrue(failureLog.delete())
        val catalog = File(work, "crashes/" + "a".repeat(64) + ".log").apply {
            parentFile.mkdirs()
            writeText("selected catalog")
        }
        assertThrows(GradleException::class.java) { outputs(failureLog).withdraw(listOf(catalog)) }
        assertEquals("selected catalog", catalog.readText())
        for (input in listOf(File(work, "failures.tsv"), File(work, "failures.sha256"))) {
            input.writeText("selected input")
            assertThrows(GradleException::class.java) { outputs(failureLog).withdraw(listOf(input)) }
            assertEquals("selected input", input.readText())
        }
        for (alias in listOf(report, marker, File(work, "failures.tsv"), catalog)) {
            assertThrows(GradleException::class.java) { outputs(alias).withdraw(emptyList()) }
        }
        assertEquals("selected catalog", catalog.readText())
    }

    @Test
    fun `all nested forks must finish and agree before a verdict can be reused`(@TempDir dir: File) {
        val input = File(dir, "policy.jar").absolutePath
        val firstHash = "a".repeat(64)
        NestedInputRecords(dir).use { records ->
            fun record(name: String, hash: String) {
                val values = Properties().apply { setProperty("", "1"); setProperty(input, hash) }
                File(records.directory, name).outputStream().use { values.store(it, null) }
            }

            assertNull(records.merge())
            record("baseline", firstHash)
            File(records.directory, "mutant").createNewFile()
            assertNull(records.merge())
            record("mutant", firstHash)
            assertEquals(mapOf(input to firstHash), records.merge())
            record("mutant", "b".repeat(64))
            assertNull(records.merge())
            record("mutant", "untracked")
            assertNull(records.merge())
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `an unreadable or malformed fork record prevents reuse until a valid record replaces it`(@TempDir dir: File) {
        NestedInputRecords(dir).use { records ->
            val worker = File(records.directory, "worker")
            assertTrue(worker.mkdir())
            assertNull(records.merge())
            assertTrue(worker.delete())

            worker.writeText("=1\ninput=\\u12G4\n")
            assertNull(records.merge())

            worker.writeText("=1\nrelative.jar=${"a".repeat(64)}\n")
            assertNull(records.merge())

            worker.writeText("=1\n")
            assertEquals(emptyMap<String, String>(), records.merge())
        }
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `closing unused fork records does not require a working directory`(@TempDir dir: File) {
        val work = File(dir, "unused")
        NestedInputRecords(work).close()
        assertFalse(work.exists())
    }

    @Test
    fun `missing fork records cannot be reused and cleanup can be retried`(@TempDir dir: File) {
        val records = NestedInputRecords(dir)
        val staging = records.directory
        assertTrue(staging.delete())
        assertNull(records.merge())
        records.close()
        records.close()
        assertFalse(staging.exists())
    }

    @Test
    fun `invalid options and a missing catalog withdraw the last completion and permit a retry`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("src/main/kotlin/A.kt", "fun number(n: Int): Int = n")
        sample.source("src/test/kotlin/ATest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            class ATest { @Test fun zero() { assertEquals(0, number(0)) } }
        """)
        File(dir, "build.gradle.kts").appendText("\n" + """
            mutakt {
                when (providers.gradleProperty("invalid").orNull) {
                    "forks" -> maxParallelForks.set(0)
                    "repeats" -> failureRepeats.set(0)
                    "tooManyRepeats" -> failureRepeats.set(6)
                    "budget" -> maxConcurrentTestProcesses.set(0)
                }
            }
            if (providers.gradleProperty("alias").isPresent) tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                report.set(layout.buildDirectory.file("mutakt/catalog/scope.tsv"))
            }
        """.trimIndent())
        val report = File(dir, "build/mutakt/report.tsv")
        val marker = File(dir, "build/mutakt/run-metadata.tsv")
        val reason = File(dir, "build/mutakt/not-judged.txt")
        val scope = File(dir, "build/mutakt/catalog/scope.tsv")
        val args = arrayOf("mutateAggregate", "--configuration-cache")
        for (invalid in listOf("forks", "repeats", "tooManyRepeats", "budget", "catalog")) {
            sample.gradle(*args, "-Pmutakt=true").build()
            assertTrue("status\tcompleted" in marker.readText())
            assertTrue(report.isFile)
            val flags = if (invalid == "catalog") emptyArray() else arrayOf("-Pmutakt=true", "-Pinvalid=$invalid")
            val failure = sample.gradle(*args, *flags, "--continue").buildAndFail()
            if (invalid == "tooManyRepeats") assertTrue("failureRepeats must be between 1 and 5, but was 6" in failure.output, failure.output)
            assertFalse("aggregate 1 unique mutants" in failure.output, failure.output)
            assertFalse(report.exists() || marker.exists() || reason.exists(), invalid)
        }
        sample.gradle(*args, "-Pmutakt=true").build()
        val before = scope.readBytes()
        val alias = sample.gradle(*args, "-Palias").buildAndFail()
        assertTrue("must use different files" in alias.output, alias.output)
        assertArrayEquals(before, scope.readBytes())
    }

    @Test
    fun `a fresh Gradle task preserves an existing custom report`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\n" + """
            tasks.named<dev.mutakt.gradle.MutateTask>("mutate") {
                if (providers.gradleProperty("outsideBuild").isPresent) report.set(layout.projectDirectory.file("custom/report.tsv"))
                else report.set(layout.buildDirectory.file("custom/foreign.tsv"))
            }
        """.trimIndent())
        val foreign = sample.source("build/custom/foreign.tsv", "existing user file")
        val failure = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").buildAndFail()
        assertTrue("cannot establish ownership" in failure.output, failure.output)
        assertEquals("existing user file", foreign.readText())
        sample.gradle("mutate", "-Pmutakt=true", "-PoutsideBuild").build()
        val external = File(dir, "custom/report.tsv")
        sample.gradle("clean").build()
        assertTrue(external.isFile)
        sample.gradle("mutate", "-Pmutakt=true", "-PoutsideBuild").build()
        assertTrue("status\tnot_judged" in File(dir, "build/mutakt/run-metadata.tsv").readText())
    }

    @Test
    fun `custom destinations require ownership and a failed publication exposes no completion`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val report = File(dir, "custom.tsv")
        val reason = File(dir, "reason.txt")
        val marker = File(dir, "elsewhere/metadata.tsv")
        val outputs = MutationOutputs(":mutate", dir, File(dir, "defaults"), work, report, reason, marker, File(dir, ".gradle/receipt"))
        report.writeText("user data")
        assertThrows(GradleException::class.java) { outputs.withdraw(emptyList()) }
        assertEquals("user data", report.readText())
        report.delete()
        outputs.withdraw(emptyList())
        outputs.workingReport.writeText("")
        outputs.workingReason.writeText("disabled")
        outputs.workingMetadata.writeText("status\tnot_judged")
        marker.parentFile.writeText("prevents metadata publication")
        assertThrows(IOException::class.java) { outputs.publish() }
        assertFalse(report.exists() || reason.exists() || marker.exists())
        marker.parentFile.delete()
        outputs.publish()
        assertEquals("disabled", reason.readText())
        report.writeText("user replacement")
        assertThrows(GradleException::class.java) { outputs.withdraw(emptyList()) }
        assertEquals("user replacement", report.readText())
    }

    @Test
    fun `a run that loses its lock around publication leaves no completed run`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val report = File(dir, "out/report.tsv")
        val reason = File(dir, "out/reason.txt")
        val marker = File(dir, "out/run-metadata.tsv")
        val outputs = MutationOutputs(":mutate", dir, File(dir, "out"), work, report, reason, marker, File(dir, ".gradle/receipt"))
        val failures = File(dir, "out/failures.tsv")
        outputs.workingReport.writeText(":#0\tGT\tA.kt\t1\tKILLED\t1\n")
        stageFailures(outputs, "diagnostics")
        outputs.workingReason.writeText("reason")
        outputs.workingMetadata.writeText("status\tcompleted")

        // 내놓기 전에 잃음: 아무것도 내놓지 않음.
        assertFalse(outputs.publishWhile { false })
        assertFalse(report.exists() || reason.exists() || marker.exists() || failures.exists())

        // 내놓는 사이 잃음: 내놓은 것을 거둠. 그사이 다른 실행이 바꾼 파일은 남김.
        var checks = 0
        assertFalse(outputs.publishWhile {
            if (++checks == 2) reason.writeText("another run's reason")
            checks == 1
        })
        assertFalse(report.exists() || marker.exists() || failures.exists())
        assertEquals("another run's reason", reason.readText())
        assertEquals("reason", outputs.workingReason.readText(), "a working file was removed")
        reason.delete()

        assertTrue(outputs.publishWhile { true })
        assertTrue(report.isFile && reason.isFile && marker.isFile && failures.isFile)
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    fun `a locked report fails withdrawal after the completion marker is removed`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val report = File(dir, "report.tsv")
        val marker = File(dir, "run-metadata.tsv")
        val outputs = MutationOutputs(":mutate", dir, dir, work, report, File(dir, "reason"), marker, File(dir, ".gradle/receipt"))
        outputs.workingReport.writeText("prior")
        outputs.workingMetadata.writeText("complete")
        outputs.publish()
        FileChannel.open(report.toPath(), StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE).use {
            assertThrows(IOException::class.java) { outputs.withdraw(emptyList()) }
            assertFalse(marker.exists())
        }
        outputs.withdraw(emptyList())
        assertFalse(report.exists())
    }

    @Test
    fun legacyReportsAndFailureLogsMustMatchTheTaskAndTheRecordedProjectPaths(@TempDir dir: File) {
        val project = File(dir, "project").apply { mkdirs() }
        val metadata = File(project, "run-metadata.tsv")
        val report = File(project, "custom.tsv").apply { writeText("old report") }
        val log = File(project, "custom-failures.tsv").apply { writeText("old diagnostic") }
        val outside = File(dir, "foreign.tsv").apply { writeText("unrelated data") }
        val receipt = File(project, "receipt")
        fun outputs(destination: File = report) = MutationOutputs(":mutate", project, project,
            File(project, "work"), destination, File(project, "not-judged.txt"), metadata, receipt, log)
        val legacy = "key\tvalue\nschema\t1\ntask\t:mutate\nstatus\tcompleted\nreport\tcustom.tsv\nfailure_log\tcustom-failures.tsv\n"
        for (text in listOf(
            legacy.replace(":mutate", ":other"),
            legacy.replace("completed", "running"),
            legacy.replace("custom.tsv", "wrong.tsv"),
            legacy.replace("custom-failures.tsv", "other-log.tsv"),
            legacy + "output_fingerprints\ttruncated\n",
            legacy + "output_fingerprints\t- - - partial\n",
        )) {
            metadata.writeText(text)
            assertThrows(GradleException::class.java) { outputs().withdraw(emptyList()) }
            assertEquals(text, metadata.readText())
            assertEquals("old report", report.readText())
            assertEquals("old diagnostic", log.readText())
        }
        metadata.writeText(legacy.replace("custom.tsv", METADATA_EXTERNAL))
        assertThrows(GradleException::class.java) { outputs(outside).withdraw(emptyList()) }
        assertEquals("unrelated data", outside.readText())
        val atLimit = (legacy + "extra\t").padEnd(1_048_575, 'x') + "\n"
        metadata.writeText(atLimit)
        outputs().checkDestinations(emptyList())
        metadata.appendText("\n")
        assertThrows(GradleException::class.java) { outputs().checkDestinations(emptyList()) }
        metadata.writeText(legacy)
        val task = outputs()
        assertTrue(task.usesPreviousPaths())
        task.checkDestinations(emptyList())
        task.rememberCheckedLayout()
        assertTrue(receipt.isFile)
        report.writeText("replacement")
        assertThrows(GradleException::class.java) { task.withdraw(emptyList()) }
        assertEquals("replacement", report.readText())
        report.writeText("old report")
        task.withdraw(emptyList())
        assertFalse(report.exists() || metadata.exists() || log.exists())
    }

    @Test
    fun nestedInputChecksRejectMissingUnreadableOrRelocatedFiles(@TempDir dir: File) {
        val receipt = File(dir, "receipt")
        val task = MutationOutputs(":mutate", dir, dir, File(dir, "work"), File(dir, "report.tsv"),
            File(dir, "reason.txt"), File(dir, "metadata.tsv"), receipt)
        assertFalse(task.nestedInputsUnchanged())
        receipt.writeText("nestedInputs=1\nbad=\\uXXXX\n")
        assertFalse(task.nestedInputsUnchanged())
        val input = File(dir, "nested.jar").apply { writeText("stable") }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(input.readBytes())
        fun record(path: String) {
            val properties = Properties().apply {
                setProperty("nestedInputs", "1")
                setProperty("input:$path", java.util.HexFormat.of().formatHex(digest))
            }
            receipt.outputStream().use { properties.store(it, null) }
        }
        record(input.name)
        assertFalse(task.nestedInputsUnchanged())
        record(input.absolutePath)
        assertTrue(task.nestedInputsUnchanged())
        input.writeText("modified")
        assertFalse(task.nestedInputsUnchanged())
        assertTrue(input.delete())
        assertFalse(task.nestedInputsUnchanged())
    }

    @Test
    fun publicationPreservesFilesThatAppearedAfterWithdrawal(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val report = File(dir, "report.tsv")
        val failures = File(dir, "failures.tsv")
        val metadata = File(dir, "run-metadata.tsv")
        val receipt = File(dir, "receipt")
        val task = MutationOutputs(":mutate", dir, dir, work, report, File(dir, "reason.txt"), metadata, receipt)
        task.withdraw(emptyList())
        task.workingReport.writeText("results")
        task.workingMetadata.writeText("status\tcompleted")
        failures.writeText("other publisher")
        val error = assertThrows(GradleException::class.java) { task.publish() }
        assertTrue("output appeared" in error.message.orEmpty())
        assertEquals("other publisher", failures.readText())
        assertFalse(report.exists() || metadata.exists() || receipt.exists())
        assertFalse(dir.listFiles().orEmpty().any { it.extension == "part" })
    }

    @Test
    fun `changing destinations withdraws the prior marker and preserves a replaced user file`(@TempDir dir: File) {
        val work = File(dir, "work").apply { mkdirs() }
        val receipt = File(dir, ".gradle/receipt")
        fun outputs(folder: File) = MutationOutputs(":mutate", dir, File(dir, "defaults"), work,
            File(folder, "report.tsv"), File(folder, "reason.txt"), File(folder, "metadata.tsv"), receipt)
        val old = File(dir, "before")
        val first = outputs(old)
        first.workingReport.writeText("")
        first.workingReason.writeText("disabled")
        first.workingMetadata.writeText("complete")
        first.publish()
        File(old, "reason.txt").writeText("user replacement")
        outputs(File(dir, "after")).withdraw(emptyList())
        assertFalse(File(old, "metadata.tsv").exists() || File(old, "report.tsv").exists())
        assertEquals("user replacement", File(old, "reason.txt").readText())

        val shared = File(dir, "shared")
        val other = outputs(shared)
        other.workingReport.writeText("")
        other.workingMetadata.writeText("completed by this task")
        other.publish()
        File(shared, "metadata.tsv").writeText("now owned by another task")
        outputs(File(dir, "elsewhere")).withdraw(emptyList())
        assertTrue(File(shared, "report.tsv").isFile)
        assertEquals("now owned by another task", File(shared, "metadata.tsv").readText())
    }
}
