package dev.mutakt.runner

import java.io.File
import java.nio.file.Path
import java.util.Properties

/** 테스트 훅과 JVM 분할이 필요한 프로젝트는 원래 Gradle Test 태스크를 별도 빌드에서 실행함. */
internal class GradleTestCommand(configuration: File) {
    private val settings = Properties().apply { configuration.inputStream().use(::load) }

    fun command(result: File, tmp: Path, worker: Int, mutant: String): List<String> {
        val run = result.parentFile
        val config = File(run, "test.properties")
        val properties = Properties().apply {
            putAll(settings)
            setProperty("result", result.path)
            setProperty("tmp", tmp.toString() + File.separator)
            setProperty("worker", worker.toString())
            setProperty("runId", mutationRunId(run.toPath()))
            setProperty("mutant", mutant)
            setProperty("run", run.path)
        }
        config.outputStream().use { properties.store(it, "mutakt test execution") }
        val init = File(run, "test.init.gradle")
        GradleTestCommand::class.java.getResourceAsStream("/mutakt-test.init.gradle")!!.use { input ->
            init.outputStream().use { input.copyTo(it) }
        }
        val gradleHome = File(settings.getProperty("gradleHome"))
        val libraries = File(gradleHome, "lib").listFiles()!!
        val launcher = libraries.firstOrNull { it.name.startsWith("gradle-gradle-cli-main-") && it.extension == "jar" }
            ?: libraries.single { it.name.startsWith("gradle-launcher-") && it.extension == "jar" }
        val jvm = listOf(
            "-cp", launcher.path, "-Dmutakt.test.configuration=${config.path}",
            "-Dorg.gradle.daemon.registry.base=${File(run, "daemon-registry").path}",
            "org.gradle.launcher.GradleMain",
            "-Dmutakt.test.configuration=${config.path}",
            "-Dorg.gradle.daemon.registry.base=${File(run, "daemon-registry").path}",
            "--no-daemon", "--no-configuration-cache", "--console=plain",
            "--project-dir", settings.getProperty("projectDir"),
            "--gradle-user-home", settings.getProperty("gradleUserHome"),
            "--project-cache-dir", File(run, "project-cache").path,
            "--init-script", init.path,
        ) + entries("initScript").flatMap { listOf("--init-script", it) } +
            entries("projectProperty").map { "-P$it" } + entries("systemProperty").map { "-D$it" } +
            entries("excludedTask").flatMap { listOf("--exclude-task", it) } +
            listOf(settings.getProperty("testTask"))
        val argDir = File(run, "gradle-command").apply { mkdirs() }
        return listOf(settings.getProperty("gradleJava")) + writeArgFiles(jvm, argDir)
    }

    private fun entries(name: String): List<String> =
        (0 until settings.getProperty("$name.count", "0").toInt()).map { settings.getProperty("$name.$it") }
}
