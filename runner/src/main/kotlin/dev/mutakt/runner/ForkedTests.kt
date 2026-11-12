package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.MUTANT_ENV
import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import java.io.File
import java.lang.ProcessBuilder.Redirect
import java.nio.charset.Charset
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.DosFileAttributeView
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random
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
 *   여기의 `java.io.tmpdir`은 실행마다 만드는 임시 디렉터리를 둘 곳으로 씀. OS 기본 문자셋으로 쓸 수 없는 경로면
 *   [workDir]에 둠.
 * @param testRunArgs 테스트 JVM의 진입점에 그대로 넘길 인자([TEST_SELECTION_OPTIONS]).
 * @param workDir 인자 파일·기준 실행 로그와 실행마다 만드는 디렉터리를 두는 곳. 이 객체를 만들 때 앞 러너가 남긴
 *   실행 디렉터리를 지워서, 두 객체가 함께 쓰면 안 됨.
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
    private val commandFactory: ((File, Path, Int, String) -> List<String>)? = null,
) {
    private val classes = ClassFingerprint(classpath, rootDir)

    // 클래스패스와 JVM 인자는 인자 파일로 넘김. 명령줄로 넘기면 Windows의 명령줄 길이 제한에 걸릴 수 있음.
    private val classpathAndJvmArgs = writeArgFiles(listOf("-cp", classpath.joinToString(File.pathSeparator)) + jvmArgs, workDir)
    private val freeWorkers = LinkedBlockingQueue((1..maxParallelForks).toList())
    private val interruptedTests = ConcurrentHashMap<String, List<String>>()
    private val crashLogs = ConcurrentHashMap<String, String>()

    /** 실패 요약 없이 끝난 실행에서 마지막 체크포인트에 실행 중이던 테스트. 직접 원인이라는 뜻은 아님. */
    fun testsRunningWhenInterrupted(mutant: String): List<String> =
        interruptedTests[mutant].orEmpty() + listOfNotNull(crashLogs[mutant]?.let { "diagnostic log (last 64 KiB): $it" })

    // 실행마다 만드는 임시 디렉터리를 둘 곳. `test` 태스크의 JVM이 임시 파일을 두는 곳과 같음. JVM 인자의
    // `java.io.tmpdir`이 가리키는 디렉터리(아직 없으면 만듦)이고, 그 인자가 없으면 시스템 임시 디렉터리임. 러너는
    // `test` 태스크의 JDK와 환경 변수로 떠서 시스템 임시 디렉터리가 같음. 프로젝트 안에는 두지 않음. 경로가 길어져
    // 유닉스 도메인 소켓을 만들지 못하고, Git처럼 상위 디렉터리로 올라가며 찾는 도구가 사용자 프로젝트를 찾음.
    private val tmpBase: Path = Path.of(
        jvmArgs.lastOrNull { it.startsWith("-Djava.io.tmpdir=") }?.substringAfter('=')
            ?: System.getProperty("java.io.tmpdir"),
    ).toAbsolutePath().let { base ->
        // 여기 만드는 디렉터리의 경로는 테스트 JVM의 명령줄로 넘어감. 명령줄은 OS 기본 문자셋(Windows는 코드 페이지)을
        // 거쳐 거기 없는 글자가 `?`가 됨. 그러면 임시 파일을 만드는 테스트와 JUnit 6의 Launcher가 실패해서, 그럴 때만
        // 작업 디렉터리에 둠. 명령줄로 넘기는 인자 파일도 거기 있어서, 테스트 JVM이 뜨는 한 그 문자셋으로 쓸 수 있음.
        if (nativeCharset.newEncoder().canEncode(base.toString())) base else workDir.toPath().toAbsolutePath()
    }.also {
        // 없을 때만 만듦. JDK 11의 createDirectories는 디렉터리를 가리키는 심볼릭 링크(macOS의 /tmp 등)에도 예외를 던짐.
        if (!Files.isDirectory(it)) Files.createDirectories(it)
    }

    init {
        // 강제로 끝난 러너는 실행 디렉터리와 임시 디렉터리를 지우지 못함. 다음 실행에 보이지는 않지만 쌓이지 않게 지움.
        workDir.listFiles().orEmpty().filter { it.name.startsWith("run-") }.forEach { deleteRunDir(it.toPath()) }
    }

    /**
     * 기준 실행의 출력. 기준 실행이 실패했을 때 원인을 볼 수 있게 남김.
     *
     * 표준 출력·오류는 UTF-8임. 기본 인코딩으로 쓰는 출력(charset을 정하지 않은 logback, JDK 17의
     * `PrintWriter(System.out)`·JUL 등)은 `test` 태스크의 `file.encoding`을 따름. 그 값이 UTF-8이 아니면(한국어
     * Windows에서 Gradle이 JDK 17로 돌 때 등) 한 줄에도 두 인코딩이 섞임. 러너는 UTF-8로 읽을 수 없는 부분을
     * [testCharset]으로 읽어 보여 줌.
     */
    val baselineLog = File(workDir, "baseline.log")

    /**
     * 테스트 JVM의 기본 인코딩. Gradle이 `test` 태스크의 JVM 인자에 늘 넣는 `-Dfile.encoding`의 값임. 이 JDK에 없는
     * 이름이면 테스트 JVM처럼 UTF-8로 보고, 값이 없어도 UTF-8로 봄.
     */
    val testCharset: Charset = jvmArgs.lastOrNull { it.startsWith("-Dfile.encoding=") }
        ?.let { runCatching { Charset.forName(it.substringAfter('=')) }.getOrNull() }
        ?: Charsets.UTF_8

    fun run(mutant: String, timeoutMillis: Long?): RunResult {
        val worker = freeWorkers.take()
        try {
            return runAs(worker, mutant, timeoutMillis).also { classes.checkUnchanged() }
        } finally {
            freeWorkers.put(worker)
        }
    }

    private fun runAs(worker: Int, mutant: String, timeoutMillis: Long?): RunResult {
        // 결과 파일을 둘 디렉터리와 임시 디렉터리 모두 이번에 새로 만든 것만 씀. 이름이 같은 디렉터리가 이미 있으면
        // 다른 이름으로 만듦. 그래서 중단된 러너가 남긴 파일을 지우지 못했어도 이번 실행에는 보이지 않음.
        val runDir = Files.createTempDirectory(workDir.toPath(), "run-")
        try {
            val tmpDir = createShortTempDirectory(tmpBase)
            // 러너가 강제로 끝나 finally가 돌지 못하면 다음 러너가 이 기록을 보고 임시 디렉터리를 지움.
            Files.writeString(runDir.resolve(TMP_DIR_RECORD), tmpDir.toString())
            return runIn(runDir, tmpDir, worker, mutant, timeoutMillis).also { result ->
                val running = runDir.resolve("running-tests.txt").toFile()
                interruptedTests[mutant] = if (result is RunResult.Finished || !running.exists()) emptyList()
                else running.readLines().filter { it.isNotBlank() }.map { "running at last checkpoint: ${unescapeField(it)}" }
            }
        } finally {
            deleteRunDir(runDir)
        }
    }

    private fun runIn(runDir: Path, tmpDir: Path, worker: Int, mutant: String, timeoutMillis: Long?): RunResult {
        val result = runDir.resolve("result.txt").toFile()
        val runId = mutationRunId(runDir)
        val command =
            listOf(java.path) + classpathAndJvmArgs + listOf(
                "-D$MUTANT_PROPERTY=$mutant",
                // 동시에 도는 JVM끼리 겹치지 않는 번호. Gradle의 test 태스크도 org.gradle.test.worker를 줘서, 이 번호로
                // 포트나 경로를 나누는 테스트는 그대로 돎.
                "-Dmutakt.worker=$worker", "-Dorg.gradle.test.worker=$worker",
                "-Dmutakt.runId=$runId",
                "-Djava.io.tmpdir=$tmpDir${File.separator}",
                // 표준 출력·오류를 UTF-8로 씀. 러너가 기준 실행 로그를 UTF-8로 읽음. 정하지 않으면 파일로 돌린 출력의
                // 인코딩이 JDK마다 다름. JDK 19부터는 플랫폼 인코딩(한국어 Windows는 MS949)이라 거기 없는 글자가 `?`가 됨.
                // JDK 17·18은 `sun.`이 붙은 이름을 읽음. 테스트가 보는 `file.encoding`은 `test` 태스크 값 그대로 둠.
                // 바꾸면 기본 인코딩을 쓰는 테스트가 `test`와 다르게 돎. 그래서 기본 인코딩으로 쓰는 출력은 그 값을
                // 따름([baselineLog]).
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8",
                mainClass, "--result", result.path,
            ) + testRunArgs
            // 테스트가 띄운 하위 프로세스는 시스템 프로퍼티를 물려받지 못해 환경 변수로도 넘김. 기준 실행에도 빈 값을 넣어
            // 러너가 물려받은 번호로 변이체가 켜지지 않게 함.
        val selectedCommand = commandFactory?.invoke(result, tmpDir, worker, mutant) ?: command
        crashLogs.remove(mutant)
        val tree = ProcessTree.start(java, selectedCommand, runDir,
            if (mutant == NO_MUTANT) Redirect.to(baselineLog) else Redirect.PIPE,
            mapOf(MUTANT_ENV to mutant, "MUTAKT_RUN_ID" to runId))
        val process = tree.process
        val output = if (mutant == NO_MUTANT) null else DiagnosticTail(process.inputStream)
        var crashed = false
        try {
            val finished = when (timeoutMillis) {
                null -> process.waitFor().let { true }
                else -> process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            }
            if (!finished) return RunResult.TimedOut
            if (!result.exists()) {
                crashed = true
                return RunResult.Crashed(
                    runDir.resolve("exit-code.txt").toFile().takeIf { it.exists() }?.readText()?.toInt() ?: process.exitValue(),
                )
            }
            val reported = result.readText()
            if (reported == NO_TEST_CLASSES_RESULT) return RunResult.NoTestClasses
            val lines = reported.lines()
            val (succeeded, failed) = lines.first().split(' ').map(String::toLong)
            return RunResult.Finished(succeeded, failed, lines.drop(1).filter { it.isNotBlank() }.map(::unescapeField))
        } finally {
            // 시간 초과이거나 기다리던 스레드가 중단돼 나온 경우에도 테스트 JVM과 그 하위 프로세스를 남기지 않음.
            // 테스트 JVM이 이미 끝나도 OS 그룹에는 그 자식들이 남아 있어 함께 끝낼 수 있음.
            try {
                tree.close()
            } finally {
                output?.close()
                if (crashed && output != null) {
                    val name = MessageDigest.getInstance("SHA-256").digest(mutant.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                    val log = File(workDir, "crashes/$name.log")
                    log.parentFile.mkdirs()
                    log.writeBytes(output.bytes())
                    crashLogs[mutant] = log.absolutePath
                }
            }
        }
    }
}

/** [processes]를 강제로 끝내고, 포트나 파일을 놓을 때까지 잠시 기다림. */
internal fun destroyAll(processes: List<ProcessHandle>) {
    processes.forEach { it.destroyForcibly() }
    processes.forEach { process -> runCatching { process.onExit().get(5, TimeUnit.SECONDS) } }
}

/**
 * OS의 기본 문자셋. 인자 파일을 쓸 때 씀. 기준 실행 로그를 읽을 때는 쓰지 않음([ForkedTests.baselineLog]).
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
internal fun writeArgFiles(args: List<String>, dir: File): List<String> {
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

/**
 * 변이체 실행의 출력을 버리는 곳.
 *
 * Windows의 `Redirect.DISCARD`는 상대 경로 `NUL`임. JDK는 작업 디렉터리와 합친 길이가 긴 상대 경로를 `\\?\`
 * 형식으로 바꿔 엶. `NUL`은 이 형식에서 장치가 아닌 네트워크 경로가 됨. 그래서 러너의 작업 디렉터리(`test` 태스크의
 * `workingDir`)가 244자 이상이면 테스트 JVM이 뜨지 못함. 장치 경로 `\\.\NUL`은 작업 디렉터리와 상관없이 열림.
 */
private val discardOutput: Redirect =
    if (System.getProperty("os.name").startsWith("Windows")) Redirect.to(File("""\\.\NUL""")) else Redirect.DISCARD

/** 인자 파일에 쓸 따옴표 문자열로 바꿈. 따옴표 안에서는 역슬래시가 이스케이프 문자임. */
private fun quoted(arg: String): String =
    "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

/**
 * [parent] 안에 이름이 4자인 새 디렉터리를 만듦. 이미 있는 이름이면 다른 이름으로 다시 만들어서, 남이 만든
 * 디렉터리를 쓰지 않음.
 *
 * 유닉스 도메인 소켓의 경로는 100자 남짓까지만 됨. 테스트가 이 안에 만드는 경로는 `test`에서보다 5자(구분자와
 * 이름)만 길어짐. 길이가 실행마다 같아서, 한도에 걸리는 테스트는 변이체 없는 실행에서부터 실패하고 변이체를 잘못
 * 잡지 않음.
 *
 * 이름을 더 줄이지 않음. 다른 프로그램과 같이 쓰는 디렉터리이고, 다 지우지 못한 실행의 디렉터리(바깥 파일의 하드
 * 링크 등)도 실행마다 쌓일 수 있음. 이름이 모자라면 빈 이름을 찾느라 끝나지 않음. 강제로 끝난 실행의 것은 다음
 * 러너가 기록한 이름으로 지워서, 이름이 적으면 그사이 남이 같은 이름으로 만든 것을 지울 수 있음.
 *
 * 시스템 임시 디렉터리는 다른 사용자도 써서, POSIX에서는 `createTempDirectory`처럼 소유자만 들어갈 수 있게 만듦.
 */
private fun createShortTempDirectory(parent: Path): Path {
    val ownerOnly: Array<FileAttribute<*>> = if ("posix" in parent.fileSystem.supportedFileAttributeViews()) {
        arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    } else {
        emptyArray()
    }
    while (true) {
        // 36진수 네 자리 중 첫 자리가 1~9인 수(41만여 개). 숫자로 시작해 Windows가 장치에 쓰는 이름(`com1` 등)이 되지 않음.
        val name = Random.nextInt(36 * 36 * 36, 10 * 36 * 36 * 36).toString(36)
        try {
            return Files.createDirectory(parent.resolve(name), *ownerOnly)
        } catch (e: FileAlreadyExistsException) {
            // 다른 이름으로 다시 만듦.
        }
    }
}

/** 실행 디렉터리에서 그 실행의 임시 디렉터리 경로를 적어 두는 파일. */
/** Stable across command construction for this attempt, distinct from every other run directory. */
internal fun mutationRunId(runDir: Path): String =
    UUID.nameUUIDFromBytes(runDir.toAbsolutePath().toString().toByteArray(Charsets.UTF_8)).toString()

private const val TMP_DIR_RECORD = "tmpdir.txt"

/**
 * 실행 디렉터리 [runDir]와 거기 적어 둔 임시 디렉터리를 지움.
 *
 * 임시 디렉터리를 다 지우지 못했으면 실행 디렉터리를 남겨, 다음 러너가 시작할 때 다시 지우게 함. 기록을 쓰다 끝난
 * 러너는 빈 파일을 남길 수 있음. 빈 경로는 러너의 작업 디렉터리(사용자 프로젝트)를 가리켜서 절대 경로만 따름.
 */
private fun deleteRunDir(runDir: Path) {
    val tmpDir = runCatching { Path.of(Files.readString(runDir.resolve(TMP_DIR_RECORD))) }.getOrNull()
        ?.takeIf { it.isAbsolute }
    val start = System.nanoTime()
    do {
        tmpDir?.let(::deleteWithoutFollowingLinks)
        if (tmpDir == null || Files.notExists(tmpDir, LinkOption.NOFOLLOW_LINKS)) deleteWithoutFollowingLinks(runDir)
        if (Files.notExists(runDir, LinkOption.NOFOLLOW_LINKS)) return
        // Windows는 JVM 종료를 알린 직후에도 bootstrap jar 등의 파일 핸들을 잠깐 쥐고 있을 수 있음.
        // 오래 잠긴 파일이나 바깥 하드 링크는 계속 기다리지 않고 기록을 남겨 다음 실행에서 다시 정리함.
        if (Thread.currentThread().isInterrupted || System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(1)) return
        try {
            Thread.sleep(25)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
    } while (true)
}

/**
 * [path]와 그 안을 지움. 링크(심볼릭 링크·Windows junction)는 따라 들어가지 않고 링크 자체만 지움. 다른 프로세스가
 * 연 파일처럼 지우지 못한 것은 남겨 둠.
 *
 * Windows는 읽기 전용 속성이 붙은 것을 지우지 않음(Git이 객체 파일을 이렇게 만듦). [path]를 만든 뒤에 생긴 것만
 * 속성을 풀고 다시 지움. 그 전부터 있던 파일은 테스트가 바깥 파일에 건 하드 링크(로컬 `git clone`의 객체 파일 등)일
 * 수 있음. 속성은 이름이 아니라 파일에 붙어서, 풀면 바깥 파일의 속성도 바뀜.
 *
 * 하드 링크는 원래 파일의 만든 때를 보여 줘서 그것으로 가려냄. Java로는 Windows에서 하드 링크 수를 읽지 못해, 실행
 * 중에 만든 바깥 파일에 건 링크는 가려내지 못함.
 *
 * `File.deleteRecursively`는 링크를 따라 들어가서, 테스트가 임시 디렉터리에 남긴 링크가 가리키는 바깥 파일까지 지움.
 *
 * @param since 이보다 나중에 생긴 것만 읽기 전용 속성을 풂. 비우면 [path]를 만든 때를 씀.
 */
internal fun deleteWithoutFollowingLinks(path: Path, since: FileTime? = null) {
    val attributes = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull() ?: return
    val start = since ?: attributes.creationTime()
    // JDK는 Windows junction을 심볼릭 링크가 아니라 디렉터리이면서 isOther(재분석 지점)인 것으로 봄.
    val isLink = attributes.isSymbolicLink || attributes.isOther
    if (attributes.isDirectory && !isLink) {
        // 디렉터리는 하드 링크가 될 수 없음. 테스트가 읽기 전용으로 바꿨더라도 안의 파일을 정리할 수 있게 함.
        // 파일의 속성은 바깥 하드 링크에도 영향을 줄 수 있어 아래의 생성 시각 검사를 그대로 따름.
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            runCatching {
                val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                Files.setPosixFilePermissions(path, permissions + setOf(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                ))
            }
        }
        runCatching { Files.newDirectoryStream(path).use { it.toList() } }.getOrDefault(emptyList())
            .forEach { deleteWithoutFollowingLinks(it, start) }
    }
    val deleted = runCatching { Files.delete(path) }
    // 읽기 전용이면 속성을 풀고 다시 지움. 링크와 start 전부터 있던 파일은 그대로 둠.
    if (deleted.exceptionOrNull() is AccessDeniedException && !isLink &&
        (attributes.isDirectory || attributes.creationTime() > start)
    ) {
        runCatching {
            Files.getFileAttributeView(path, DosFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)?.setReadOnly(false)
            Files.delete(path)
        }
    }
}
