package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

@EnabledIfSystemProperty(named = "mutakt.test.replaceOutput", matches = "true")
class ReplacesOutputBeforeFailure {
    @Test
    fun fail() {
        System.setOut(PrintStream(ByteArrayOutputStream()))
        System.clearProperty("mutakt.mutant")
        throw AssertionError("failure after replacing System.out")
    }
}

@EnabledIfSystemProperty(named = "mutakt.test.halt", matches = "true")
class HaltsDuringTest {
    @Test fun halt() = Runtime.getRuntime().halt(23)
}

class TestRunMainDiagnosticsTest {
    @Test
    fun `ordinary mutant failures keep the test identity exception class and test line only`(@TempDir dir: File) {
        val testClass = ReplacesOutputBeforeFailure::class.java.name
        val names = File(dir, "names.txt").apply { writeText(testClass) }
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            jvmArgs = listOf("-Dmutakt.test.replaceOutput=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
            workDir = dir, rootDir = dir,
        )
        val failed = tests.run(":#0", 30_000) as RunResult.Finished
        assertEquals(1, failed.failed)
        val log = File(dir, "failures.tsv")
        tests.writeFailureLog(log)
        assertTrue(log.isFile, "a valid failing result returned without its assertion diagnostics")
        val row = log.readLines().drop(1).single().split('\t')
        assertEquals(listOf("failure", ":#0", "1", escapeField(failed.failedTests.single()), "java.lang.AssertionError"), row.take(5))
        assertTrue(row.last().matches(Regex(Regex.escape(testClass) + ":[1-9][0-9]*")), row.toString())
    }

    @Test
    fun `an abrupt JVM exit keeps the last running test for diagnosis`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(HaltsDuringTest::class.java.name) }
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            jvmArgs = listOf("-Dmutakt.test.halt=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
            workDir = dir, rootDir = dir,
        )
        assertEquals(RunResult.Crashed(23), tests.run("halt", 30_000))
        val diagnostics = tests.testsRunningWhenInterrupted("halt")
        assertEquals(1, diagnostics.count { it.contains("HaltsDuringTest") })
        assertTrue(diagnostics.any { it.contains("crashes") }, diagnostics.toString())
    }

    @Test
    fun `failure diagnostics use the original output even if a test replaces System out`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(ReplacesOutputBeforeFailure::class.java.name) }
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File),
            jvmArgs = listOf("-Dmutakt.test.replaceOutput=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
            workDir = dir,
            rootDir = dir,
        )

        val result = tests.run(NO_MUTANT, 30_000) as RunResult.Finished
        assertEquals(0, result.succeeded)
        assertEquals(1, result.failed)
        assertTrue(result.failedTests.single().contains("ReplacesOutputBeforeFailure") && result.failedTests.single().contains("fail()"))
        val output = tests.baselineLog.readText()
        assertTrue("failure after replacing System.out" in output, output)
        assertTrue("ReplacesOutputBeforeFailure" in output, output)
        val failures = File(dir, "failures.tsv")
        tests.writeFailureLog(failures)
        assertEquals(false, failures.exists())
    }
}
