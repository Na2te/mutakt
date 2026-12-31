package dev.mutakt.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class MutationInputsTest {
    @Test
    fun `build inputs include nested scripts and sources but skip generated trees`(@TempDir dir: File) {
        fun file(name: String) = File(dir, name).apply {
            parentFile.mkdirs()
            writeText("input")
        }
        val root = file("settings.gradle.kts")
        val script = file("lib/tools/check.gradle")
        val catalog = file("lib/gradle/versions.toml")
        val properties = file("lib/gradle.properties")
        val source = file("lib/src/main/kotlin/build/Plugin.kt")
        val resource = file("lib/src/main/resources/settings.conf")
        file("lib/build/generated.gradle")
        file("lib/.cache/ignored.gradle.kts")
        file("lib/node_modules/ignored.toml")
        file("lib/src/.cache/ignored.kt")
        file("lib/out/skip.gradle")
        file("lib/other.kt")
        file("lib/src/other/node_modules/package.json")
        val dirs = listOf(dir, File(dir, "lib"), File(dir, "absent"))
        val skipped = listOf(File(dir, "lib/out"))
        assertEquals(listOf(catalog, properties, script, root), buildLogicFiles(dirs, sources = false, skipped = skipped))
        assertEquals(listOf(catalog, properties, source, resource, script, root), buildLogicFiles(dirs, skipped = skipped))
    }

    @Test
    fun `init scripts are regular files at the requested depth and explicit paths may be absent`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val init = File(dir, "init.d").apply { mkdirs() }
        val missing = File(dir, "init.gradle")
        val later = File(init, "z.gradle").apply { createNewFile() }
        val earlier = File(init, "a.gradle.kts").apply { createNewFile() }
        File(init, "ignore.txt").createNewFile()
        File(init, "folder.gradle").mkdir()
        val inputs = project.providers.of(BuildFileList::class.java) {
            it.parameters.explicit.set(listOf(missing.path))
            it.parameters.shallowDirs.set(listOf(init.path))
            it.parameters.shallowPattern.set(""".*\.gradle(\.kts)?""")
            it.parameters.scriptDirs.set(emptyList())
            it.parameters.skippedDirs.set(emptyList())
            it.parameters.deepDirs.set(emptyList())
        }
        assertEquals(listOf(missing.path, earlier.path, later.path), inputs.get())
    }

    @Test
    fun `the test environment ignores session noise but tracks explicit overrides and nested builds`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val task = project.tasks.register("mutate", MutateTask::class.java).get()
        task.autoTestNG.set(false)
        task.useGradleTest.set(false)
        task.ignoredEnvironmentVariables.set(setOf("TMP.*"))
        fun fingerprint(process: Map<String, String>, overrides: Map<String, String> = emptyMap()): String {
            task.processEnvironment.set(process)
            task.testEnvironment.set(overrides)
            return task.testEnvironmentFingerprint.get()
        }
        val plain = fingerprint(emptyMap())
        for (name in listOf("PWD", "CODEX_SESSION", "TMP.file", "MUTAKT_MUTANT")) {
            assertEquals(plain, fingerprint(mapOf(name to "changes")), name)
        }
        assertEquals(plain, fingerprint(emptyMap(), mapOf("MUTAKT_MUTANT" to "ignored")))
        assertNotEquals(plain, fingerprint(mapOf("TMPXfile" to "tracked")))
        assertNotEquals(plain, fingerprint(emptyMap(), mapOf("TMP.file" to "chosen")))
        assertNotEquals(plain, fingerprint(emptyMap(), mapOf("PWD" to "chosen")))
        val overridden = mapOf("MODE" to "test")
        val inherited = mapOf("MODE" to "local")
        assertEquals(fingerprint(emptyMap(), overridden), fingerprint(inherited, overridden))
        task.useGradleTest.set(true)
        assertNotEquals(fingerprint(emptyMap(), overridden), fingerprint(inherited, overridden))
        task.removedTestEnvironment.set(setOf("MODE"))
        assertNotEquals(fingerprint(emptyMap()), fingerprint(inherited))
        task.useGradleTest.set(false)
        assertEquals(plain, fingerprint(inherited))
    }

    @Test
    fun `coverage agents are matched by jar name and only report destinations are stripped`(@TempDir dir: File) {
        val options = File(dir, "agent options.txt")
        val kover = "-javaagent:agents/kover-jvm-agent-0.9.jar=file:$options"
        val jacoco = "-javaagent:agents/jacocoagent.jar=output=file"
        val bridged = "-javaagent:agents/jacoco-coverage-agent-0.8.jar"
        for (arg in listOf(jacoco, bridged)) {
            assertTrue(isJacocoAgent(arg))
            assertTrue(isCoverageAgent(arg))
            assertNull(koverAgentArgsFile(arg))
        }
        for (arg in listOf("jacocoagent.jar", "kover-jvm-agent-0.9.jar=file:$options", "-javaagent:other.jar=file:$options")) {
            assertFalse(isJacocoAgent(arg))
            assertFalse(isCoverageAgent(arg))
            assertNull(koverAgentArgsFile(arg))
        }
        assertFalse(isJacocoAgent(kover))
        assertTrue(isCoverageAgent(kover))
        assertEquals(options, koverAgentArgsFile(kover))
        assertNull(koverAgentArgsFile("-javaagent:kover-jvm-agent-0.9.jar=other"))
        assertNull(readKoverAgentOptions(options))
        options.writeText("report.file=out.ic\ninclude=org.app.*\nreport.append=true\nreport.file.extra=keep\n")
        assertEquals("include=org.app.*\nreport.file.extra=keep", readKoverAgentOptions(options))
    }
}
