package dev.mutakt.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PrepareJacocoAgentTest {
    @Test
    fun `a distribution without the agent cannot produce an agent file`(@TempDir dir: File) {
        val archive = File(dir, "distribution.zip")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("docs/jacocoagent.jar"))
            it.write(byteArrayOf(1, 2, 3))
        }
        val destination = File(dir, "out/agent.jar")
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val task = project.tasks.register("prepareAgent", PrepareJacocoAgent::class.java).get()
        task.distribution.from(archive)
        task.agent.set(destination)

        val failure = assertThrows(IllegalStateException::class.java) { task.extract() }
        assertEquals("JaCoCo distribution has no jacocoagent.jar", failure.message)
        assertFalse(destination.exists())
    }
}
