package dev.mutakt.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.File
import javax.inject.Inject

/** 러너의 `EXIT_RESTART`와 같은 값. 시간 초과 뒤 JVM을 새로 띄워 이어 달라는 뜻임. */
private const val EXIT_RESTART = 3

/**
 * `mutate` 태스크. 변이를 넣어 컴파일한 코드에 러너를 돌리고 결과를 요약해 출력함.
 *
 * 러너는 Gradle과 다른 JVM에서 돎. 끝나지 않는 변이체 때문에 JVM을 버려야 할 때 Gradle까지 멈추지 않게
 * 하려는 것임. 러너가 [EXIT_RESTART]로 끝나면 새 JVM으로 다시 띄워 남은 변이체를 이어 감.
 */
@DisableCachingByDefault(because = "Runs the whole test suite once per mutant; caching the report is rarely a win")
abstract class MutateTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    /** 러너 JVM의 클래스패스. 러너·JUnit Launcher·변이체 스위치만 들어감. */
    @get:Classpath
    abstract val runnerClasspath: ConfigurableFileCollection

    /** 대상 모듈·테스트·테스트 엔진. 러너가 실행마다 새 클래스로더로 읽음. */
    @get:Classpath
    abstract val testClasspath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testClassesDirs: ConfigurableFileCollection

    /**
     * 변이체 목록 파일. `-Pmutakt=true`가 없으면 비어 있고, 그때 태스크는 안내와 함께 실패함.
     *
     * `main` 소스가 없는 모듈은 컴파일이 생략되어 파일이 없음. 없는 파일을 허용하려고 `@InputFile`이 아니라
     * `@InputFiles`임.
     */
    @get:Optional
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalog: RegularFileProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun mutate() {
        if (!catalog.isPresent) throw GradleException("mutakt: run with -Pmutakt=true so the code is compiled with mutants")
        // 목록 첫 줄은 머리글임(컴파일러 플러그인의 MutantCatalog 형식).
        val catalogFile = catalog.get().asFile
        val mutantCount = if (catalogFile.exists()) catalogFile.readLines().drop(1).count { it.isNotBlank() } else 0
        if (mutantCount == 0) {
            logger.lifecycle("mutakt: no mutation points found, nothing to test")
            return
        }
        // 이전 실행의 결과가 남아 있으면 러너가 이어 하기로 알고 건너뛰므로 먼저 지움.
        val reportFile = report.get().asFile.apply { delete() }
        val classpathFile = File(temporaryDir, "test-classpath.txt").apply { writeText(testClasspath.files.joinToString("\n")) }
        do {
            val result = exec.javaexec {
                it.classpath = runnerClasspath
                it.mainClass.set("dev.mutakt.runner.MainKt")
                it.args(
                    "--catalog", catalog.get().asFile.path,
                    "--report", reportFile.path,
                    "--test-classes", testClassesDirs.files.filter(File::exists).joinToString(File.pathSeparator),
                    "--classpath-file", classpathFile.path,
                )
                it.isIgnoreExitValue = true
            }
            if (result.exitValue != 0 && result.exitValue != EXIT_RESTART) {
                throw GradleException("mutakt runner failed with exit code ${result.exitValue}")
            }
        } while (result.exitValue == EXIT_RESTART)
        summarize(reportFile, mutantCount)
    }

    private fun summarize(reportFile: File, mutantCount: Int) {
        // 결과 파일의 열은 id·연산자·파일·줄·판정 순임(러너의 MutationReport 형식).
        val rows = if (reportFile.exists()) reportFile.readLines().filter { it.isNotBlank() }.map { it.split('\t') } else emptyList()
        // 러너가 정상 종료 코드로 끝났는데 판정이 모자라면, 테스트가 System.exit으로 러너 JVM을 끝낸 경우 등임.
        if (rows.size != mutantCount) {
            throw GradleException(
                "mutakt: the runner judged ${rows.size} of $mutantCount mutants and stopped; a test may have called System.exit",
            )
        }
        // 시간 초과도 잡은 것으로 셈.
        val survivors = rows.filter { it[4] == "SURVIVED" }
        val score = (rows.size - survivors.size) * 100 / rows.size
        logger.lifecycle("mutakt: ${rows.size} mutants, ${survivors.size} survived, score $score%")
        survivors.forEach { logger.lifecycle("  survived  ${File(it[2]).name}:${it[3]}  ${it[1]}") }
        logger.lifecycle("mutakt: report at ${reportFile.toURI()}")
    }
}
