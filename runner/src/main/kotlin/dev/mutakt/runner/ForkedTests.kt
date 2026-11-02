package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.MUTANT_ENV
import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

/**
 * 테스트를 실행마다 새 JVM에서 돌림.
 *
 * static·`lazy` 값, JDBC 드라이버 등록, 시스템 프로퍼티처럼 JVM 하나에 남는 상태가 다음 실행에 이어지지 않음.
 * 끝나지 않는 변이체는 그 JVM만 끝내면 됨. 대신 실행마다 JVM을 띄우는 시간이 듦.
 *
 * [run]은 여러 스레드에서 동시에 불러도 됨. 동시에 도는 JVM마다 1부터 [maxParallelForks]까지의 번호를 하나씩
 * 줌. 결과 파일과 임시 디렉터리(`java.io.tmpdir`)는 실행마다 새 디렉터리에 둠. 프로젝트 디렉터리나 고정 포트처럼
 * 테스트가 직접 고른 자원은 나누지 못함.
 *
 * [run]은 테스트 JVM이 읽는 클래스가 이 객체를 만들 때와 달라졌으면 결과 대신 예외를 던짐([ClassFingerprint]).
 *
 * @param java 테스트를 돌릴 `java` 실행 파일.
 * @param classpath 대상 모듈·테스트·테스트 엔진과 러너(`TestRunMain`·JUnit Launcher).
 * @param jvmArgs 테스트 JVM에 그대로 넘길 인자. mutakt가 정하는 프로퍼티는 명령줄에서 이 뒤에 놓여 이 값보다 우선함.
 * @param testRunArgs 테스트 JVM의 진입점에 그대로 넘길 인자([TEST_SELECTION_OPTIONS]).
 * @param workDir 인자 파일·기준 실행 로그와 실행마다 만드는 디렉터리를 두는 곳.
 * @param rootDir 빌드의 루트 디렉터리. 이 안의 jar도 바뀌는지 지켜봄.
 * @param maxParallelForks 동시에 띄울 수 있는 테스트 JVM 수.
 * @param mainClass 테스트 JVM의 진입점. 테스트에서 가짜 진입점을 넣을 때만 바꿈.
 */
class ForkedTests(
    private val java: File,
    classpath: List<File>,
    jvmArgs: List<String> = emptyList(),
    private val testRunArgs: List<String> = emptyList(),
    private val workDir: File,
    rootDir: File,
    maxParallelForks: Int = 1,
    private val mainClass: String = "dev.mutakt.runner.TestRunMain",
) {
    private val classes = ClassFingerprint(classpath, rootDir)

    // 클래스패스와 JVM 인자는 인자 파일로 넘김. 명령줄로 넘기면 Windows의 명령줄 길이 제한에 걸릴 수 있음.
    private val classpathAndJvmArgs = writeArgFiles(listOf("-cp", classpath.joinToString(File.pathSeparator)) + jvmArgs, workDir)
    private val freeWorkers = LinkedBlockingQueue((1..maxParallelForks).toList())

    /** 기준 실행의 출력. 기준 실행이 실패했을 때 원인을 볼 수 있게 남김. */
    val baselineLog = File(workDir, "baseline.log")

    fun run(mutant: String, timeoutMillis: Long?): RunResult {
        val worker = freeWorkers.take()
        try {
            return runAs(worker, mutant, timeoutMillis).also { classes.checkUnchanged() }
        } finally {
            freeWorkers.put(worker)
        }
    }

    private fun runAs(worker: Int, mutant: String, timeoutMillis: Long?): RunResult {
        // 파일 시스템이 새로 만들어 주는 디렉터리를 씀. 이름을 직접 정하면 중단된 러너가 남긴 디렉터리를 다시 쓰게 됨.
        // 그래서 앞 실행의 파일을 지우지 못했어도 이번 실행에는 보이지 않음.
        val runDir = Files.createTempDirectory(workDir.toPath(), "run-")
        try {
            return runIn(runDir, worker, mutant, timeoutMillis)
        } finally {
            deleteWithoutFollowingLinks(runDir)
        }
    }

    private fun runIn(runDir: Path, worker: Int, mutant: String, timeoutMillis: Long?): RunResult {
        val result = runDir.resolve("result.txt").toFile()
        val tmpDir = Files.createDirectory(runDir.resolve("tmp"))
        val process = ProcessBuilder(
            // 변이를 넣은 메서드는 HotSpot이 JIT 컴파일하지 않는 크기(8000바이트)를 넘기 쉬움. 넘으면 인터프리터로만 돌아
            // 열 배 넘게 느려지고 시간 제한이 있는 테스트와 코드의 결과가 바뀜. 인자 파일보다 앞에 둬서 사용자 JVM 인자가 이김.
            listOf(java.path, "-XX:-DontCompileHugeMethods") + classpathAndJvmArgs + listOf(
                "-D$MUTANT_PROPERTY=$mutant",
                // 동시에 도는 JVM끼리 겹치지 않는 번호. Gradle의 test 태스크도 org.gradle.test.worker를 줘서, 이 번호로
                // 포트나 경로를 나누는 테스트는 그대로 돎.
                "-Dmutakt.worker=$worker", "-Dorg.gradle.test.worker=$worker",
                "-Djava.io.tmpdir=$tmpDir",
                mainClass, "--result", result.path,
            ) + testRunArgs,
        )
            .redirectErrorStream(true)
            .redirectOutput(if (mutant == NO_MUTANT) Redirect.to(baselineLog) else Redirect.DISCARD)
            // 테스트가 띄운 하위 프로세스는 시스템 프로퍼티를 물려받지 못해 환경 변수로도 넘김. 기준 실행에도 빈 값을 넣어
            // 러너가 물려받은 번호로 변이체가 켜지지 않게 함.
            .apply { environment()[MUTANT_ENV] = mutant }
            .start()
        try {
            // 테스트 JVM과 그 하위 프로세스가 표준 입력을 읽으면 `test` 태스크에서처럼 바로 입력 끝을 받게 함.
            // 닫지 않으면 읽기가 끝나지 않음. 시간 제한이 없는 기준 실행은 멈추고 변이체는 시간 초과로 잘못 잡힘.
            // NUL로 돌리지 않음. Windows의 JDK 17·21에서는 `System.in.available()`이 `test`와 달리 예외를 던짐.
            process.outputStream.close()
            val finished = when (timeoutMillis) {
                null -> process.waitFor().let { true }
                else -> process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            if (!finished) return RunResult.TimedOut
            if (!result.exists()) return RunResult.Crashed(process.exitValue())
            val (succeeded, failed) = result.readText().split(' ').map(String::toLong)
            return RunResult.Finished(succeeded, failed)
        } finally {
            // 시간 초과이거나 기다리던 스레드가 중단돼 나온 경우에도 테스트 JVM과 그 하위 프로세스를 남기지 않음.
            // 테스트 JVM이 끝난 뒤에는 하위 프로세스를 찾을 수 없어 함께 모아 끝냄.
            if (process.isAlive) destroyAll(process.descendants().toList() + process.toHandle())
        }
    }
}

/** [processes]를 강제로 끝내고, 포트나 파일을 놓을 때까지 잠시 기다림. */
internal fun destroyAll(processes: List<ProcessHandle>) {
    processes.forEach { it.destroyForcibly() }
    processes.forEach { process -> runCatching { process.onExit().get(5, TimeUnit.SECONDS) } }
}

/**
 * OS의 기본 문자셋. 인자 파일을 쓰고 기준 실행 로그를 읽을 때 씀.
 *
 * `native.encoding`은 JDK 17에 생긴 프로퍼티라, 러너가 JDK 11~16에서 돌면 없음. 그때는 OS가 파일 이름·명령줄에 쓰는
 * `sun.jnu.encoding`을 씀.
 */
internal val nativeCharset: Charset =
    Charset.forName(System.getProperty("native.encoding") ?: System.getProperty("sun.jnu.encoding"))

/**
 * [args]를 [dir]의 인자 파일에 적고, `java` 명령줄에서 그 파일들을 가리키는 인자를 돌려줌.
 *
 * `java`는 명령줄의 `@파일`만 펼침. 인자 파일 안의 `@파일`은 진입점 클래스 이름으로 읽어 테스트 JVM이 뜨지 못함.
 * 그래서 `@`로 시작하는 인자는 `test` 태스크에서처럼 명령줄의 같은 자리에 두고, 그 앞뒤 인자를 서로 다른 인자
 * 파일에 적음. 순서가 그대로라 같은 프로퍼티는 뒤에 준 값이 이김.
 *
 * `java`는 인자 파일을 플랫폼 기본 인코딩으로 읽어서, 한글 경로가 깨지지 않게 같은 인코딩으로 씀.
 */
private fun writeArgFiles(args: List<String>, dir: File): List<String> {
    val commandLine = mutableListOf<String>()
    val part = mutableListOf<String>()
    var files = 0
    fun writePart() {
        val file = File(dir, "java-${files++}.args")
        file.writeText(part.joinToString("\n", transform = ::quoted), nativeCharset)
        commandLine += "@${launcherPath(file)}"
        part.clear()
    }
    for (arg in args) {
        if (arg.startsWith("@")) {
            writePart()
            commandLine += arg
        } else {
            part += arg
        }
    }
    writePart()
    return commandLine
}

/**
 * `java`가 [file]을 인자 파일로 열 수 있는 경로.
 *
 * `java`는 JVM을 띄우기 전에 인자 파일을 C 런타임으로 열어서, Windows에서는 MAX_PATH(260자) 이상인 경로를 열지
 * 못함. 그런 경로는 길이 제한이 없는 `\\?\` 형식으로 바꿈. 이 형식은 `.`·`..`를 풀지 않아 먼저 절대 경로로 정리함.
 */
internal fun launcherPath(file: File): String {
    val path = file.toPath().toAbsolutePath().normalize().toString()
    return when {
        !System.getProperty("os.name").startsWith("Windows") || path.length < 260 -> path
        // 네트워크 공유 폴더(`\\서버\공유`)는 `\\?\UNC\서버\공유` 형식을 씀.
        path.startsWith("""\\""") -> """\\?\UNC\""" + path.removePrefix("""\\""")
        else -> """\\?\""" + path
    }
}

/** 인자 파일에 쓸 따옴표 문자열로 바꿈. 따옴표 안에서는 역슬래시가 이스케이프 문자임. */
private fun quoted(arg: String): String =
    "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

/**
 * [path]와 그 안을 지움. 링크(심볼릭 링크·Windows junction)는 따라 들어가지 않고 링크 자체만 지움. 지우지 못한
 * 파일은 남겨 둠.
 *
 * `File.deleteRecursively`는 링크를 따라 들어가서, 테스트가 임시 디렉터리에 남긴 링크가 가리키는 바깥 파일까지 지움.
 */
internal fun deleteWithoutFollowingLinks(path: Path) {
    val attributes = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull() ?: return
    // JDK는 Windows junction을 심볼릭 링크가 아니라 디렉터리이면서 isOther(재분석 지점)인 것으로 봄.
    if (attributes.isDirectory && !attributes.isSymbolicLink && !attributes.isOther) {
        runCatching { Files.newDirectoryStream(path).use { it.toList() } }.getOrDefault(emptyList())
            .forEach(::deleteWithoutFollowingLinks)
    }
    runCatching { Files.delete(path) }
}
