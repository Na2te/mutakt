package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.EngineDiscoveryRequest
import org.junit.platform.engine.ExecutionRequest
import org.junit.platform.engine.TestEngine
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.EngineDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.TimeUnit

@EnabledIfSystemProperty(named = "mutakt.test.replaceOutput", matches = "true")
class ReplacesOutputBeforeFailure {
    @Test
    fun fail() {
        check(MutantSwitch.getActiveMutant() == System.getProperty(MutantSwitch.MUTANT_PROPERTY))
        System.setOut(PrintStream(ByteArrayOutputStream()))
        System.clearProperty("mutakt.mutant")
        throw AssertionError("failure after replacing System.out")
    }
}

@EnabledIfSystemProperty(named = "mutakt.test.halt", matches = "true")
class HaltsDuringTest {
    @Test fun halt() = Runtime.getRuntime().halt(23)
}

class EmptyDiscoveryFactory {
    @TestFactory fun cases() = emptyList<DynamicTest>()
}

internal fun startupFailureEngineClasspath(dir: File): File {
    val services = File(dir, "services")
    val provider = File(services, "META-INF/services/" + TestEngine::class.java.name)
    provider.parentFile.mkdirs()
    provider.writeText(TestRunMainDiagnosticsTest.StartupFailureEngine::class.java.name)
    return services
}

private const val SHUTDOWN_MARKER = "mutakt.test.shutdownMarker"

@EnabledIfSystemProperty(named = SHUTDOWN_MARKER, matches = ".+")
class WritesOnShutdown {
    @Test fun registerHook() {
        val marker = File(System.getProperty(SHUTDOWN_MARKER))
        Runtime.getRuntime().addShutdownHook(Thread {
            marker.writeText("started")
            Thread.sleep(java.lang.Long.getLong("mutakt.test.hookMillis", 400L))
            marker.writeText("finished")
        })
    }
}

class TestRunMainDiagnosticsTest {
    @Test
    fun `a slow shutdown hook is stopped after the grace period without losing the result`(@TempDir dir: File) {
        val marker = File(dir, "slow-hook.txt")
        val names = File(dir, "names.txt").apply { writeText(WritesOnShutdown::class.java.name) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            jvmArgs = listOf("-D$SHUTDOWN_MARKER=${marker.absolutePath}", "-Dmutakt.test.hookMillis=15000"),
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "junit-jupiter"),
        )
        assertEquals(RunResult.Finished(1, 0), tests.run(NO_MUTANT, 30_000))
        assertEquals("started", marker.takeIf { it.isFile }?.readText())
    }

    @Test
    fun `a passing test JVM lets a short shutdown hook finish`(@TempDir dir: File) {
        val marker = File(dir, "hook.txt")
        val names = File(dir, "names.txt").apply { writeText(WritesOnShutdown::class.java.name) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            jvmArgs = listOf("-D$SHUTDOWN_MARKER=${marker.absolutePath}"),
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "junit-jupiter"),
        )
        assertEquals(RunResult.Finished(1, 0), tests.run(NO_MUTANT, 30_000))
        assertEquals("finished", marker.takeIf { it.isFile }?.readText())
    }

    class StartupFailureEngine : TestEngine {
        override fun getId() = "startup-failure"

        override fun discover(request: EngineDiscoveryRequest, uniqueId: UniqueId): EngineDescriptor =
            object : EngineDescriptor(uniqueId, "Startup failure") {
                override fun mayRegisterTests() = true
            }

        override fun execute(request: ExecutionRequest) {
            val root = request.rootTestDescriptor
            request.engineExecutionListener.executionStarted(root)
            val failure = TestExecutionResult.failed(IllegalStateException("engine startup failed"))
            request.engineExecutionListener.executionFinished(root, failure)
        }
    }

    @Test
    fun `an engine failing before it registers tests reports its failure`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(FakeRunIdChild::class.java.name) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            extraClasspath = listOf(startupFailureEngineClasspath(dir)),
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "startup-failure"),
        )
        assertEquals(RunResult.Finished(0, 1, listOf("[engine:startup-failure]")), tests.run(NO_MUTANT, 30_000))
    }

    @Test
    fun `a damaged test class is reported to discovery instead of being silently filtered out`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { mkdir() }
        File(classes, "DamagedTest.class").writeBytes(byteArrayOf(1, 2, 3))
        val names = File(dir, "names.txt").apply { writeText("DamagedTest") }
        val tests = runnerFixtureProcess(
            workDir = dir,
            extraClasspath = listOf(classes),
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "junit-jupiter"),
        )
        val outcome = tests.run(NO_MUTANT, 30_000)
        val diagnostic = File(dir, "baseline.log").readText()
        assertTrue("DamagedTest" in diagnostic && "ClassFormatError" in diagnostic, diagnostic)
        assertTrue(outcome is RunResult.Finished && outcome.failed == 1L, outcome.toString())
    }

    @Test
    fun `a helper class and an empty dynamic factory produce distinct discovery results`(@TempDir dir: File) {
        val names = File(dir, "names.txt")
        val tests = runnerFixtureProcess(
            workDir = dir,
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "junit-jupiter"),
        )
        names.writeText(FakeRunIdChild::class.java.name)
        assertEquals(RunResult.NoTestsDiscovered, tests.run(NO_MUTANT, 30_000))
        names.writeText(EmptyDiscoveryFactory::class.java.name)
        assertEquals(RunResult.Finished(succeeded = 0, failed = 0), tests.run(NO_MUTANT, 30_000))
    }

    @Test
    fun `an ordinary failing baseline reports the test without writing verification details`(@TempDir dir: File) {
        val testClass = ReplacesOutputBeforeFailure::class.java.name
        val names = File(dir, "names.txt").apply { writeText(testClass) }
        val result = File(dir, "result.txt")
        val log = File(dir, "output.txt")
        // Inspect the result directory before the usual ForkedTests cleanup.
        val command = listOf(ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path")) +
            fixtureJvmArgs(listOf("-Dmutakt.test.replaceOutput=true", "-D${MutantSwitch.MUTANT_PROPERTY}=$NO_MUTANT")) +
            listOf(fixtureMainClass, "--result", result.path, "--test-class-names-file", names.path)
        val child = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "baseline did not finish")
            assertEquals(0, child.exitValue(), log.readText())
        } finally {
            child.destroyForcibly().waitFor()
        }
        val failed = readTestResult(result) as RunResult.Finished
        assertEquals(1, failed.failed)
        assertTrue(testClass in failed.failedTests.single())
        assertTrue("failure after replacing System.out" in log.readText())
        assertFalse(File(dir, "assertions.tsv").exists())
    }

    @Test
    fun `mutant and control failures keep the same test details with distinct record types`(@TempDir dir: File) {
        val testClass = ReplacesOutputBeforeFailure::class.java.name
        val names = File(dir, "names.txt").apply { writeText(testClass) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            jvmArgs = listOf("-Dmutakt.test.replaceOutput=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
        )
        val failed = tests.run(":#0", 30_000) as RunResult.Finished
        assertEquals(1, failed.failed)
        assertEquals(failed, tests.runControl(":#0", 30_000))
        val log = File(dir, "failures.tsv")
        tests.writeFailureLog(log)
        assertTrue(log.isFile, "a valid failing result returned without its assertion diagnostics")
        val rows = log.readLines().drop(1).map { it.split('\t') }
        assertEquals(listOf("failure", "control_failure"), rows.map { it.first() })
        val row = rows.first()
        assertEquals(listOf("failure", ":#0", "1", escapeField(failed.failedTests.single()), "java.lang.AssertionError"), row.take(5))
        assertTrue(row.last().matches(Regex(Regex.escape(testClass) + ":[1-9][0-9]*")), row.toString())
        assertEquals(row.drop(1), rows.last().drop(1))
    }

    @Test
    fun `an abrupt JVM exit keeps the last running test for diagnosis`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(HaltsDuringTest::class.java.name) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            jvmArgs = listOf("-Dmutakt.test.halt=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
        )
        assertEquals(RunResult.Crashed(23), tests.run("halt", 30_000))
        val diagnostics = tests.testsRunningWhenInterrupted("halt")
        assertEquals(1, diagnostics.count { it.contains("HaltsDuringTest") })
        assertTrue(diagnostics.any { it.contains("crashes") }, diagnostics.toString())
    }

    @Test
    fun `failure diagnostics use the original output even if a test replaces System out`(@TempDir dir: File) {
        val names = File(dir, "names.txt").apply { writeText(ReplacesOutputBeforeFailure::class.java.name) }
        val tests = runnerFixtureProcess(
            workDir = dir,
            jvmArgs = listOf("-Dmutakt.test.replaceOutput=true"),
            testRunArgs = listOf("--test-class-names-file", names.path),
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
