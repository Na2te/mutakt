package dev.mutakt.runner

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * 별도 빌드의 `Test` 태스크가 테스트를 시작할 때 실제 클래스패스·`testClassesDirs`가 러너가 준 복사본인지 적는 실행
 * 디렉터리의 파일. 같으면 `ok`, 다르면 그 차이임. `doFirst` 등이 값을 바꿔 원본을 읽으면 그 실행은 얼린 클래스로 돈 것이
 * 아니어서 러너가 판정을 멈춤([ForkedTests]).
 */
internal const val CLASSPATH_CHECK = "classpath-check.txt"

/** 테스트 훅과 JVM 분할이 필요한 프로젝트는 원래 Gradle Test 태스크를 별도 빌드에서 실행함. */
internal class GradleTestCommand(configuration: File) {
    private val settings = Properties().apply { configuration.inputStream().use(::load) }

    /**
     * 별도 빌드에 넘기는 모든 경로. 클래스패스(`testClasspath`·`runnerClasspath`)와 테스트 클래스를 찾는 `testClassesDirs`.
     * 러너는 이것을 모두 복사본에 넣어야 하고, [useSnapshot]은 넣지 않은 경로가 있으면 실패함.
     */
    val snapshotInputs: List<File> get() = SNAPSHOT_LISTS.flatMap { entries(it) }.map(::File)

    /** 별도 빌드의 테스트 JVM이 받는 `-javaagent` jar. 러너는 이것도 복사함([ClasspathSnapshot.mapJavaAgents]). */
    val javaAgents: List<File> get() = javaAgentJars(entries("jvmArg"))

    /**
     * 별도 빌드의 `Test` 태스크가 [snapshot]의 복사본을 읽게 클래스패스와 `testClassesDirs`, JVM 인자의 `-javaagent` jar를
     * 바꿈. 그 태스크는 시작할 때 실제로 받은 클래스패스와 `testClassesDirs`를 이 값과 비교해 적음([CLASSPATH_CHECK]). 다르면
     * 러너가 판정을 멈춤. JVM 인자는 init script가 `allJvmArgs`에 그대로 넣음.
     */
    fun useSnapshot(snapshot: ClasspathSnapshot) {
        for (name in SNAPSHOT_LISTS) {
            val mapped = snapshot.map(entries(name).map(::File))
            (0 until settings.getProperty("$name.count", "0").toInt()).forEach { settings.remove("$name.$it") }
            settings.setProperty("$name.count", mapped.size.toString())
            mapped.forEachIndexed { index, file -> settings.setProperty("$name.$index", file.path) }
        }
        snapshot.mapJavaAgents(entries("jvmArg")).forEachIndexed { index, arg -> settings.setProperty("jvmArg.$index", arg) }
        settings.setProperty("frozenClasspath", "true")
    }

    /** 시험에서 별도 빌드에 넘길 설정을 보려고 씀. 사본이라 바꿔도 이 객체에 영향이 없음. */
    internal fun settingsForTest(): Properties = Properties().apply { putAll(settings) }

    /**
     * [clearTaskTimeout]이 참이면 별도 빌드가 `test` 태스크의 `timeout`을 지움. mutakt가 제한을 거는 실행(대조·변이·반복)은
     * 그 제한이 실행을 끊어야 하고, 사용자 `timeout`이 먼저 끊으면 판정이 아님([RunResult.StoppedByGradle]).
     */
    fun command(
        result: File, tmp: Path, worker: Int, mutant: String, clearTaskTimeout: Boolean, verificationControl: Boolean = false,
    ): List<String> {
        val run = result.parentFile
        val config = File(run, "test.properties")
        val properties = Properties().apply {
            putAll(settings)
            settings.getProperty("nestedInputDirectory")?.let { directory ->
                // An empty record survives when the build stops before reporting its inputs.
                val record = Files.createTempFile(File(directory).toPath(), "fork-", ".properties")
                setProperty("nestedInputRecord", record.toString())
            }
            setProperty("result", result.path)
            setProperty("tmp", tmp.toString() + File.separator)
            setProperty("worker", worker.toString())
            setProperty("runId", mutationRunId(run.toPath()))
            setProperty("mutant", mutant)
            setProperty("verificationControl", verificationControl.toString())
            setProperty("run", run.path)
            setProperty("clearTaskTimeout", clearTaskTimeout.toString())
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
        ) + listOfNotNull(settings.getProperty("maxWorkers")?.let { "--max-workers=$it" }) +
            (if (settings.getProperty("offline").toBoolean()) listOf("--offline") else emptyList()) +
            entries("initScript").flatMap { listOf("--init-script", it) } +
            entries("includedBuild").flatMap { listOf("--include-build", it) } +
            entries("projectProperty").map { "-P$it" } + entries("systemProperty").map { "-D$it" } +
            entries("excludedTask").flatMap { listOf("--exclude-task", it) } +
            listOf(settings.getProperty("testTask"))
        val argDir = File(run, "gradle-command").apply { mkdirs() }
        return listOf(settings.getProperty("gradleJava")) + writeArgFiles(jvm, argDir)
    }

    private companion object {
        val SNAPSHOT_LISTS = listOf("testClasspath", "runnerClasspath", "testClassesDir")
    }

    private fun entries(name: String): List<String> =
        (0 until settings.getProperty("$name.count", "0").toInt()).map { settings.getProperty("$name.$it") }
}
