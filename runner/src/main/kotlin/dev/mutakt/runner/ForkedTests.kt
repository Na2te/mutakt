package dev.mutakt.runner

import dev.mutakt.runtime.MUTANT_PROPERTY
import dev.mutakt.runtime.NO_MUTANT
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * 테스트를 실행마다 새 JVM에서 돌림.
 *
 * static·`lazy` 값, JDBC 드라이버 등록, 시스템 프로퍼티처럼 JVM 하나에 남는 상태가 다음 실행에 이어지지 않음.
 * 끝나지 않는 변이체는 그 JVM만 끝내면 됨. 대신 실행마다 JVM을 띄우는 시간이 듦.
 *
 * @param java 테스트를 돌릴 `java` 실행 파일.
 * @param classpath 대상 모듈·테스트·테스트 엔진과 러너(`TestRunMain`·JUnit Launcher).
 * @param testClasses 테스트 클래스 디렉터리를 경로 구분자로 이은 것.
 * @param workDir 인자 파일·결과 파일·기준 실행 로그를 두는 디렉터리.
 * @param mainClass 테스트 JVM의 진입점. 테스트에서 가짜 진입점을 넣을 때만 바꿈.
 */
class ForkedTests(
    private val java: File,
    classpath: List<File>,
    private val testClasses: String,
    workDir: File,
    private val mainClass: String = "dev.mutakt.runner.TestRunMain",
) {
    // 클래스패스는 인자 파일로 넘김. 명령줄로 넘기면 Windows의 명령줄 길이 제한에 걸릴 수 있음.
    // java는 인자 파일을 플랫폼 기본 인코딩으로 읽어서, 한글 경로가 깨지지 않게 같은 인코딩으로 씀.
    // 따옴표 안에서는 역슬래시와 따옴표가 이스케이프 문자라 한 번 더 이스케이프함.
    private val argFile = File(workDir, "classpath.args").apply {
        val paths = classpath.joinToString(File.pathSeparator) { it.path.replace("\\", "\\\\").replace("\"", "\\\"") }
        writeText("-cp \"$paths\"", Charset.forName(System.getProperty("native.encoding")))
    }
    private val result = File(workDir, "result.txt")

    /** 기준 실행의 출력. 기준 실행이 실패했을 때 원인을 볼 수 있게 남김. */
    val baselineLog = File(workDir, "baseline.log")

    fun run(mutant: Long, timeoutMillis: Long?): RunResult {
        result.delete()
        val process = ProcessBuilder(
            java.path, "@${argFile.path}", "-D$MUTANT_PROPERTY=$mutant", mainClass,
            "--test-classes", testClasses, "--result", result.path,
        )
            .redirectErrorStream(true)
            .redirectOutput(if (mutant == NO_MUTANT) Redirect.to(baselineLog) else Redirect.DISCARD)
            .start()
        val finished = when (timeoutMillis) {
            null -> process.waitFor().let { true }
            else -> process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        }
        if (!finished) {
            process.destroyForcibly().waitFor()
            return RunResult.TimedOut
        }
        if (!result.exists()) return RunResult.Crashed(process.exitValue())
        val (succeeded, failed) = result.readText().split(' ').map(String::toLong)
        return RunResult.Finished(succeeded, failed)
    }
}
