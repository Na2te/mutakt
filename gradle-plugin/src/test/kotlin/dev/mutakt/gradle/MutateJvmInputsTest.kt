package dev.mutakt.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

class MutateJvmInputsTest {
    @Test
    fun `a file removed between inspection and opening is distinct from a readable file`(@TempDir dir: File) {
        val agent = File(dir, "agent.jar")
        val removedBeforeOpen = object : File(agent.path) {
            override fun isFile(): Boolean = super.isFile().also { check(agent.delete()) }
        }
        agent.writeText("old")
        assertEquals("unreadable", contentHash(removedBeforeOpen))
        assertEquals("absent", contentHash(agent))
        assertEquals("not a file", contentHash(dir))

        val bytes = ByteArray(128 * 1024 + 1) { it.toByte() }
        agent.writeBytes(bytes)
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), contentHash(agent))
    }

    @Test
    fun `JVM input fingerprints follow only files read from the test working directory`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val task = project.tasks.register("mutate", MutateTask::class.java).get()
        val work = File(dir, "test work").apply { mkdirs() }
        val args = File(dir, "other.args").apply { writeText("-javaagent:extra.jar\n") }
        File(work, "vm.args").writeText("-agentpath:native.bin=debug\n")
        val agent = File(work, "extra.jar").apply { writeText("a") }
        val native = File(work, "native.bin").apply { writeText("b") }
        task.testWorkingDir.set(work)
        task.testJvmArgs.set(listOf("@", "@@literal", "@vm.args", "@$args", "--disable-@files", "@ignored"))
        val files = task.testJvmArgumentFiles.get()
        val code = task.testJvmAgentFiles.get()
        assertEquals(listOf("@vm.args", "@$args"), files.map { it.substringBefore('\t') })
        assertEquals(listOf("-agentpath:native.bin=debug", "-javaagent:extra.jar"), code.map { it.substringBefore('\t') })

        native.writeText("new native code")
        assertNotEquals(code[0], task.testJvmAgentFiles.get()[0])
        assertEquals(code[1], task.testJvmAgentFiles.get()[1])
        agent.writeText("new JVM code")
        assertNotEquals(code[1], task.testJvmAgentFiles.get()[1])
        assertEquals(files, task.testJvmArgumentFiles.get())
    }

    @Test
    fun `a missing argument file and a directory produce distinct inputs without phantom agents`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val task = project.tasks.register("mutate", MutateTask::class.java).get()
        task.testWorkingDir.set(dir)
        task.testJvmArgs.set(listOf("@vm.args"))
        val absent = task.testJvmArgumentFiles.get()
        assertEquals(emptyList<String>(), task.testJvmAgentFiles.get())
        File(dir, "vm.args").mkdir()
        assertNotEquals(absent, task.testJvmArgumentFiles.get())
        assertEquals(emptyList<String>(), task.testJvmAgentFiles.get())
    }
}
