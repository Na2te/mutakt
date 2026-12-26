package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

class GradleTestCommandTest {
    @Test
    fun `the nested Test task gets the classpath copy for its classpath and test discovery`(@TempDir dir: File) {
        val testClasses = File(dir, "build/classes/kotlin/test").apply { mkdirs(); File(this, "ATest.class").writeText("A") }
        val main = File(dir, "build/classes/kotlin/main").apply { mkdirs() }
        val runnerJar = File(dir, "runner.jar").apply { writeText("jar") }
        val configuration = File(dir, "gradle-test.properties")
        Properties().apply {
            setProperty("gradleHome", dir.path)
            listOf("testClasspath" to listOf(testClasses, main, File(dir, "missing")), "runnerClasspath" to listOf(runnerJar),
                "testClassesDir" to listOf(testClasses)).forEach { (name, files) ->
                setProperty("$name.count", files.size.toString())
                files.forEachIndexed { index, file -> setProperty("$name.$index", file.path) }
            }
        }.let { properties -> configuration.outputStream().use { properties.store(it, null) } }
        val command = GradleTestCommand(configuration)
        // 러너는 별도 빌드에 넘기는 세 목록을 모두 복사함(Main). 셋 다 들어 있는지 봄.
        assertEquals(listOf(testClasses, main, File(dir, "missing"), runnerJar, testClasses), command.snapshotInputs)
        val snapshot = ClasspathSnapshot.take(command.snapshotInputs, File(dir, "work/cp"), null)

        command.useSnapshot(snapshot)
        val written = command.settingsForTest()

        val copies = File(dir, "work/cp").canonicalFile
        assertEquals("true", written.getProperty("frozenClasspath"))
        assertEquals("2", written.getProperty("testClasspath.count"), "the missing entry was not left out")
        listOf("testClasspath.0", "testClasspath.1", "runnerClasspath.0", "testClassesDir.0").forEach {
            assertTrue(File(written.getProperty(it)).canonicalFile.startsWith(copies), "$it is not a copy: ${written.getProperty(it)}")
        }
        assertEquals(written.getProperty("testClasspath.0"), written.getProperty("testClassesDir.0"))
        snapshot.close()

        // 복사하지 않은 경로가 있으면 빼지 않고 실패함.
        val partial = ClasspathSnapshot.take(listOf(testClasses), File(dir, "work/cp"), null)
        try {
            assertThrows(IllegalStateException::class.java) { GradleTestCommand(configuration).useSnapshot(partial) }
        } finally {
            partial.close()
        }
    }

    @Test
    fun `the nested Test task gets copies of the agent jars in its JVM arguments`(@TempDir dir: File) {
        val testClasses = File(dir, "build/classes/kotlin/test").apply { mkdirs() }
        val agent = File(dir, "agent/build/libs/agent.jar").apply { parentFile.mkdirs(); writeText("agent") }
        val missing = File(dir, "missing.jar")
        val configuration = File(dir, "gradle-test.properties")
        Properties().apply {
            setProperty("gradleHome", dir.path)
            setProperty("testClasspath.count", "1")
            setProperty("testClasspath.0", testClasses.path)
            listOf("-Xmx1g", "-javaagent:$agent=mode=a,b=c", "-javaagent:$missing").let { args ->
                setProperty("jvmArg.count", args.size.toString())
                args.forEachIndexed { index, arg -> setProperty("jvmArg.$index", arg) }
            }
        }.let { properties -> configuration.outputStream().use { properties.store(it, null) } }
        val command = GradleTestCommand(configuration)
        assertEquals(listOf(agent, missing), command.javaAgents)
        val snapshot = ClasspathSnapshot.take(command.snapshotInputs, File(dir, "work/cp"), null, javaAgents = command.javaAgents)

        command.useSnapshot(snapshot)
        val written = command.settingsForTest()

        // init script는 이 인자를 별도 빌드의 `allJvmArgs`에 그대로 넣음.
        assertEquals("3", written.getProperty("jvmArg.count"))
        assertEquals("-Xmx1g", written.getProperty("jvmArg.0"))
        val copied = written.getProperty("jvmArg.1")
        val copy = File(copied.removePrefix("-javaagent:").substringBefore('='))
        assertTrue(copy.canonicalFile.startsWith(File(dir, "work/cp").canonicalFile), "the agent is not a copy: $copied")
        assertEquals("agent", copy.readText())
        assertEquals("mode=a,b=c", copied.substringAfter('='))
        assertEquals("-javaagent:$missing", written.getProperty("jvmArg.2"))
        snapshot.close()
    }

    @Test
    fun `whether the task timeout is cleared reaches the nested build through its properties`(@TempDir dir: File) {
        File(dir, "lib").mkdirs()
        File(dir, "lib/gradle-gradle-cli-main-1.0.jar").writeText("jar")
        val configuration = File(dir, "gradle-test.properties")
        Properties().apply {
            setProperty("gradleHome", dir.path)
            setProperty("gradleJava", "java")
            setProperty("projectDir", dir.path)
            setProperty("gradleUserHome", dir.path)
            setProperty("testTask", ":test")
            setProperty("environment.count", "1")
            setProperty("environment.0", "CHECK_MODE=strict")
        }.let { properties -> configuration.outputStream().use { properties.store(it, null) } }
        val command = GradleTestCommand(configuration)

        for (clear in listOf(true, false)) {
            val run = File(dir, "run-$clear").apply { mkdirs() }
            command.command(File(run, "result.txt"), dir.toPath(), 1, "1", clear)
            val written = Properties().apply { File(run, "test.properties").inputStream().use(::load) }
            assertEquals(clear.toString(), written.getProperty("clearTaskTimeout"))
            assertEquals(":test", written.getProperty("testTask"))
            assertEquals("1", written.getProperty("environment.count"))
            assertEquals("CHECK_MODE=strict", written.getProperty("environment.0"))
        }
    }

    @Test
    fun `the nested command selects the Gradle launcher among distribution libraries`(@TempDir dir: File) {
        val lib = File(dir, "lib").apply { mkdirs() }
        File(lib, "annotations.jar").createNewFile()
        val configuration = File(dir, "settings.properties")
        Properties().apply {
            setProperty("gradleHome", dir.path)
            setProperty("gradleJava", "java")
            setProperty("projectDir", dir.path)
            setProperty("gradleUserHome", dir.path)
            setProperty("testTask", ":test")
        }.let { properties -> configuration.outputStream().use { properties.store(it, null) } }
        val command = GradleTestCommand(configuration)
        fun selectedLauncher(name: String): File {
            val run = File(dir, name).apply { mkdirs() }
            val args = command.command(File(run, "result"), dir.toPath(), 1, "", false)
            val expanded = expandJavaArgumentFiles(args.drop(1), dir)
            assertEquals("-cp", expanded.first())
            return File(expanded[1])
        }
        assertThrows(NoSuchElementException::class.java) { selectedLauncher("unrelated-only") }
        val legacy = File(lib, "gradle-launcher-8.3.jar").apply { createNewFile() }
        assertEquals(legacy, assertDoesNotThrow<File> { selectedLauncher("legacy") })
        val modern = File(lib, "gradle-gradle-cli-main-9.8.2.jar").apply { createNewFile() }
        assertEquals(modern, selectedLauncher("modern"))
    }
}
