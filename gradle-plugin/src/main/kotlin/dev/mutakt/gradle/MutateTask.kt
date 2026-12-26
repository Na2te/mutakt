package dev.mutakt.gradle

import dev.mutakt.jvm.CRASH_LOG_LIMIT
import dev.mutakt.jvm.DIAGNOSTIC_ATTEMPT_BYTES
import dev.mutakt.jvm.FAILURE_LOG_BYTES
import dev.mutakt.jvm.javaArgumentFileTokens
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.EmptyFileVisitor
import org.gradle.api.file.FileVisitDetails
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.file.ReproducibleFileVisitor
import org.gradle.api.logging.LogLevel
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject

/** mutate가 중첩 빌드에 더하는 init script. 플러그인 리소스에 있고 실행할 때 작업 디렉터리에 꺼냄. */
private const val NESTED_INIT_SCRIPT = "mutakt-nested.init.gradle"

/** 바깥 빌드의 명령줄 `--tests`를 중첩 빌드의 `test`에 넣는 init script. [NESTED_INIT_SCRIPT]처럼 꺼냄. */
private const val NESTED_SELECTION_SCRIPT = "mutakt-selection.init.gradle"

/** 파일 내용의 SHA-256. 없거나 읽지 못하면 그 사실을 적은 글. 읽지 못하던 파일을 읽게 되어도 값이 바뀜. */
internal fun contentHash(file: File): String = when {
    !file.exists() -> "absent"
    !file.isFile -> "not a file"
    else -> try {
        digest(file)
    } catch (e: IOException) {
        "unreadable"
    }
}

/**
 * [args] 중 `java`가 인자 파일로 읽는 `@` 인자와 그 파일. 상대 경로는 [workingDir] 기준임. `@@`로 시작하는 인자는 `@` 하나로
 * 시작하는 보통 인자이고, `--disable-@files` 뒤의 인자는 파일로 읽지 않음.
 */
private fun jvmArgumentFiles(args: List<String>, workingDir: File): List<Pair<String, File>> =
    args.takeWhile { it != "--disable-@files" }.filter { it.startsWith("@") && it != "@" && !it.startsWith("@@") }.map { arg ->
        arg to File(arg.removePrefix("@")).let { if (it.isAbsolute) it else File(workingDir, it.path) }
    }

/** 인자 파일 [file]의 인자. `java`처럼 OS 기본 인코딩으로 읽음. 없거나 읽지 못하면 빈 목록. */
private fun readJvmArgumentFile(file: File): List<String> = try {
    val charset = System.getProperty("native.encoding")?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charset.defaultCharset()
    javaArgumentFileTokens(file.readBytes(), charset)
} catch (e: IOException) {
    emptyList()
}


/** 테스트 JVM이 코드로 읽는 파일을 가리키는 인자(`-javaagent:<jar>[=옵션]`, `-agentpath:<라이브러리>[=옵션]`)의 그 파일. 아니면 `null`. */
internal fun jvmCodeFile(jvmArg: String): File? = when {
    jvmArg.startsWith("-javaagent:") -> javaAgentJar(jvmArg)
    jvmArg.startsWith("-agentpath:") -> File(jvmArg.removePrefix("-agentpath:").substringBefore('='))
    else -> null
}

/** 익명 클래스의 이름(`Outer$1`). */
private val ANONYMOUS_CLASS = Regex(""".*\$\d+""")

/** `1 mutant`·`2 mutants`처럼 수에 맞춘 변이체 수. */
private fun mutants(count: Int) = if (count == 1) "1 mutant" else "$count mutants"

internal class TaskResult(val rows: List<List<String>>, val reason: String?) {
    val status = if (rows.isEmpty()) "not_judged" else "completed"
}

/** 정상 종료한 러너도 판정을 다 마쳤거나 빈 보고서와 미판정 사유를 함께 남겨야 함. 변이체가 없으면 사유도 필요 없음. */
internal fun readTaskResult(task: String, catalog: TaskCatalog?, report: File, notJudged: File): TaskResult {
    if (!report.isFile) throw GradleException("mutakt: missing mutation report for $task")
    val rows = checkTaskReport(task, catalog, report.readLines())
    val reason = notJudged.takeIf { it.isFile }?.readText()
    val expected = catalog?.points?.size ?: 0
    if (reason != null) {
        if (rows.isNotEmpty()) throw GradleException("mutakt: $task has both mutation verdicts and a not-judged reason")
        if (reason.isBlank()) throw GradleException("mutakt: empty not-judged reason for $task")
    } else if (rows.size != expected) {
        throw GradleException("mutakt: the runner judged ${rows.size} of ${mutants(expected)} and stopped")
    }
    return TaskResult(rows, reason)
}

/** JUnit Platform Launcher가 테스트 엔진을 찾는 ServiceLoader 등록 파일. */
internal const val TEST_ENGINE_SERVICE = "META-INF/services/org.junit.platform.engine.TestEngine"

/** ServiceLoader 등록 파일에서 주석과 빈 줄을 빼고 엔진 이름을 확인함. */
internal fun InputStream.hasEngineProvider(matches: (String) -> Boolean = String::isNotEmpty): Boolean =
    BufferedReader(reader()).use { service ->
        service.lineSequence().any { matches(it.substringBefore('#').trim()) }
    }

/**
 * 클래스패스 항목 [entry]에 JUnit Platform 테스트 엔진이 등록되어 있는지. JVM처럼 확장자에 관계없이 아카이브를 확인함.
 *
 * Launcher나 엔진 API(`junit-platform-engine`)만 있으면 Launcher가 엔진을 찾지 못해 테스트를 하나도 돌리지 못함.
 * Kotest처럼 JUnit 밖의 엔진도 이 파일로 등록함.
 */
internal fun hasTestEngine(entry: File): Boolean = try {
    when {
        entry.isDirectory -> {
            val service = File(entry, TEST_ENGINE_SERVICE)
            service.isFile && service.inputStream().hasEngineProvider()
        }
        entry.isFile -> ZipFile(entry).use { archive ->
            val service = archive.getEntry(TEST_ENGINE_SERVICE)
            service != null && archive.getInputStream(service).hasEngineProvider()
        }
        else -> false
    }
} catch (e: IOException) {
    // Git LFS 포인터처럼 열 수 없는 아카이브는 클래스패스의 다음 항목을 계속 확인함.
    false
}

/**
 * 환경 변수 지문에서 빼는 변수. 셸과 터미널이 작업 폴더·셸 깊이·실행한 명령·세션에 따라 넣는 값이라 테스트 결과와 상관없음.
 *
 * 넣으면 `cd`, 새 터미널 탭, 실패한 명령 하나만으로 모든 변이체를 다시 판정함.
 * 테스트의 작업 폴더는 [MutateTask.testWorkingDirPath]가 따로 봄.
 *
 * `=`로 시작하는 이름은 cmd.exe만 만드는 드라이브별 작업 폴더(`=C:`), 직전 명령의 종료 코드(`=ExitCode`·`=ExitCodeAscii`),
 * `=::`임. POSIX 이름에는 `=`가 들어갈 수 없고 `set`으로도 만들 수 없어, 테스트가 읽는 변수는 빠지지 않음.
 */
private val SHELL_BOOKKEEPING = Regex("""OLDPWD|PWD|SHLVL|_|=.*|WT_SESSION|TERM_SESSION_ID|ITERM_SESSION_ID|TMUX_PANE""")

/**
 * 환경 변수 지문에서 늘 빼는 에이전트·IDE 세션 변수의 이름. `*`는 아무 글자나 맞음.
 *
 * 에이전트나 IDE를 새로 열 때마다 세션 ID·PID·토큰·소켓 경로가 바뀜. 테스트가 읽을 변수가 아니라서, 넣으면 몇 시간 걸린
 * `mutate`가 세션이 바뀐 것만으로 처음부터 다시 돎. 빌드가 더 빼려면 [MutaktExtension.ignoredEnvironmentVariables]를 씀.
 *
 * `AI_AGENT`는 에이전트 이름과 버전(`claude-code_2-1-322_agent`)을 담아 에이전트가 업데이트되면 바뀜.
 * `EFC_*`는 Windows 11이 로그온마다 `EFC_<탐색기 PID>_<해시>=1`로 만들어 이름이 바뀜.
 */
private val SESSION_ENVIRONMENT_NAMES =
    listOf("CLAUDE_*", "CLAUDECODE", "AI_AGENT", "CODEX_*", "PASEO_*", "VSCODE_*", "SESSIONNAME", "EFC_*")

/** `*`만 와일드카드인 이름 패턴을 정규식으로 바꿈. 나머지 글자는 그대로 맞춤. */
private fun nameGlob(pattern: String): Regex =
    Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })

/**
 * `mutate` 태스크. 변이를 넣어 컴파일한 코드에 러너를 돌림. 결과 요약은 뒤이어 도는 [MutateSummaryTask]가 출력함.
 *
 * 러너는 Gradle과 다른 JVM에서 돌고, 테스트는 러너가 실행마다 새로 띄우는 JVM에서 돎.
 */
@DisableCachingByDefault(because = "Runs the whole test suite once per mutant; caching the report is rarely a win")
abstract class MutateTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:Inject
    protected abstract val workerLeases: org.gradle.internal.work.WorkerLeaseService

    // Gradle can reuse the same configuration after --max-workers changes. Read the live build service as a task input.
    @get:Input
    @get:Optional
    val nestedMaxWorkers: Int? get() = if (runsGradleTest.get()) workerLeases.maxWorkerCount else null

    @get:Internal
    internal val testValueInputs = TestValueInputs()

    @get:Input
    val testValueHashes: Map<String, String> get() = testValueInputs.hashes()

    /** 러너와 JUnit Launcher. 러너 JVM의 클래스패스이고, 테스트 JVM의 클래스패스에도 덧붙음. */
    @get:Classpath
    abstract val runnerClasspath: ConfigurableFileCollection

    /** 대상 모듈·테스트·테스트 엔진. */
    @get:Classpath
    abstract val testClasspath: ConfigurableFileCollection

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

    @get:Optional @get:Input
    abstract val scopeModule: Property<String>

    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    val compilerScopeFiles: List<File> get() = catalog.orNull?.asFile?.let(::scopeFiles).orEmpty()

    @get:OutputFile
    abstract val report: RegularFileProperty

    /**
     * 판정하지 못한 변이체가 있을 때 그 까닭을 적는 파일. 없으면 파일도 없음.
     *
     * 경고는 [MutateSummaryTask]가 이 파일을 읽어 찍음. 로그로만 남기면 UP-TO-DATE로 건너뛴 다음 실행에서 사라짐.
     */
    @get:OutputFile
    abstract val notJudged: RegularFileProperty

    /** 실행 메타데이터(`key<TAB>value`)를 적는 파일. 결과 파일 옆에 두고, 결과 파일처럼 실행 전에 지우며 실패한 실행은 남기지 않음. */
    @get:OutputFile
    abstract val runMetadata: RegularFileProperty

    /** Structured diagnostics for ordinary failed mutant executions, published before the completion marker. */
    @get:OutputFile abstract val failureLog: RegularFileProperty

    @get:Input val outputLayout: List<String> get() = publication().layoutFingerprints()

    @get:Internal abstract val defaultOutputDirectory: DirectoryProperty
    @get:Internal abstract val reservedCatalogs: ConfigurableFileCollection
    @get:Internal internal abstract val currentReports: Property<CurrentReports>

    /** 메타데이터의 경로를 이 디렉터리 기준 상대 경로로 적어 사용자 홈 경로를 남기지 않음. */
    @get:Internal
    abstract val projectDir: Property<File>

    /**
     * 선택한 변이 대상 소스가 변이하지 않는 디렉터리(그 프로젝트의 빌드 디렉터리). 메타데이터에 적으므로 입력으로 둠.
     * `targetProject`가 있으면 소비 프로젝트가 아니라 대상 프로젝트의 것임.
     */
    @get:Input
    abstract val excludedSourceRoots: ListProperty<String>

    /** Android variant 이름. 메타데이터에 적으므로 입력으로 둠. */
    @get:Input
    @get:Optional
    abstract val variant: Property<String>

    /** [MutaktExtension.targetProject]. 메타데이터에 적으므로 입력으로 둠. */
    @get:Input
    @get:Optional
    abstract val targetProjectPath: Property<String>

    /** 변이 대상 소스 프로젝트의 디렉터리. [excludedSourceRoots]를 이 기준 상대 경로로 적음. 없으면 [projectDir]. */
    @get:Internal
    abstract val sourceProjectDir: Property<File>

    /** 러너와 테스트를 돌릴 JVM. 기본값은 `test` 태스크의 JVM이라 툴체인 설정을 따름. */
    @get:Nested
    abstract val javaLauncher: Property<JavaLauncher>

    /** Gradle이 테스트 의존성을 고를 때 맞추는 Java 버전. `targetCompatibility`나 툴체인에서 옴. 엔진 안내의 JUnit 버전을 고르는 데 씀. */
    @get:Internal
    abstract val testTargetJava: Property<Int>

    /** 테스트 JVM을 동시에 몇 개까지 띄울지. 기본값은 [MutaktExtension.maxParallelForks]를 따름. */
    @get:Input
    abstract val maxParallelForks: Property<Int>

    @get:Input
    @get:Optional
    abstract val maxConcurrentTestProcesses: Property<Int>

    /** 실패한 변이체를 연달아 다시 돌리는 횟수. 기본값은 [MutaktExtension.failureRepeats]를 따름. 판정이 달라져 입력. */
    @get:Input
    abstract val failureRepeats: Property<Int>

    @get:Input
    abstract val logCharset: Property<String>

    @get:Internal
    abstract val requestedExecutionMode: Property<String>

    /** Safe run settings. Gradle tracks exactly the values that a reused report will show. */
    @get:Input
    val reportedSettings: Map<String, String>
        get() = mapOf(
            "requested_execution_mode" to requestedExecutionMode.get(),
            "snapshot_max_bytes" to snapshotMaxBytes.get().toString(),
            "snapshot_max_files" to snapshotMaxFiles.get().toString(),
            "ignored_environment_pattern_count" to ignoredEnvironmentVariables.get().size.toString(),
            "configured_test_max_parallel_forks" to testMaxParallelForks.get().toString(),
            "configured_test_fork_every" to testForkEvery.get().toString(),
            "configured_test_filter_patterns" to ignoredTestFilterPatterns.get().size.toString(),
            "configured_test_timeout_millis" to (testTimeout.orNull?.let { limit ->
                try { limit.toMillis().toString() } catch (_: ArithmeticException) { Long.MAX_VALUE.toString() }
            } ?: "none"),
            "timeout_floor_override_millis" to (timeoutFloorMillis.orNull?.toString() ?: "none"),
        )

    /** 구성 단계에 정한 실행 방식. 참이면 Gradle 실행 방식임. 거짓이어도 [runsGradleTest]가 테스트 클래스를 보고 바꿀 수 있음. */
    @get:Input
    abstract val useGradleTest: Property<Boolean>

    /**
     * `testExecution`이 `auto`이고 `test`가 `useTestNG()`인지. 그러면 실행할 때 테스트 클래스 파일을 보고 직접 실행이
     * 빠뜨리는 클래스가 있으면 Gradle 실행 방식으로 돌림([gradleTestNGSelection]).
     */
    @get:Input
    abstract val autoTestNG: Property<Boolean>

    /**
     * 이번 실행이 별도 Gradle 빌드로 `test`를 돌리는지. [useGradleTest]이거나, [autoTestNG]인데 `testng` 엔진이 고르지 않는
     * 클래스(스위트 훅만 있는 클래스 등)가 있으면 참임.
     *
     * 테스트 클래스는 구성 단계 뒤에 컴파일되고 구성 캐시는 구성 단계의 값을 다시 씀. 그래서 이 값은 입력을 읽을 때(앞 태스크가
     * 끝난 뒤) 구함.
     */
    @get:Input
    val runsGradleTest: Provider<Boolean>
        get() = useGradleTest.zip(autoTestNG) { gradle, auto -> gradle || (auto && testNGSelection().outsideEngine != null) }

    @get:Input
    @get:Optional
    abstract val directFrameworkProblem: Property<String>

    /** 직접 JUnit 실행이 따르지 못하고 `test` 태스크를 돌려야 지켜지는 설정의 이름(예: `finalizedBy (:report)`). 경고와 안내용이라 입력이 아님. */
    @get:Internal
    abstract val testExecutionSettings: ListProperty<String>

    @get:Internal
    abstract val gradleTestSettings: MapProperty<String, String>

    /** 이 빌드와 빌드 로직의 스크립트·설정 파일. 입력은 [gradleBuildFileContents]임. */
    @get:Internal
    abstract val gradleBuildFiles: ConfigurableFileCollection

    /**
     * [gradleBuildFiles]마다 [rootDir] 기준 경로와 내용의 해시. 고치면 `test`의 설정이 바뀔 수 있어 다시 돎.
     *
     * 파일 모음의 `RELATIVE` 입력은 따로 넘긴 파일마다 이름만 봄. 그러면 `gradle/a/policy.gradle`과 `gradle/b/policy.gradle`의
     * 내용을 맞바꿔도 같은 입력이라 경로와 내용을 짝지어 둠. 루트 기준이라 다른 위치로 옮긴 같은 빌드에서도 값이 같음. 다른
     * 드라이브처럼 상대 경로로 바꿀 수 없는 파일은 절대 경로로 둠.
     *
     * 파일 모음을 입력 파일로 선언하지 않음. 그러면 Gradle이 다른 태스크의 출력 안에 든 스크립트를 선언하지 않은 의존으로 보고 멈춤.
     */
    @get:Input
    val gradleBuildFileContents: List<String>
        get() = gradleBuildFiles.files.map { file ->
            val path = runCatching { file.relativeTo(rootDir.get()).invariantSeparatorsPath }.getOrElse { file.absolutePath }
            "$path\t${contentHash(file)}"
        }.sorted()

    /** `-I`로 넘긴 init script와 Gradle이 스스로 읽는 init script(`init.gradle`, `init.d`). 중첩 빌드도 같은 파일을 읽음. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val gradleInitScripts: ConfigurableFileCollection

    @get:Input
    val gradleTestSettingsFingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(
            gradleTestSettings.get().toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" }.toByteArray(),
        ).let { HexFormat.of().formatHex(it) }

    /** `test` 태스크의 JVM 인자. JaCoCo만 별도의 출력 없는 에이전트로 바꾸고 나머지는 그대로 넘김. */
    @get:Input
    abstract val testJvmArgs: ListProperty<String>

    /**
     * [testJvmArgs]의 `@` 인자 파일(`jvmArgs("@jvm.args")`)마다 인자 그대로의 글과 내용의 해시. 파일 안의 인자를 바꾸면 다시 돎.
     *
     * 테스트 JVM의 `java`가 [testWorkingDir] 기준으로 파일을 읽어 그 기준으로 찾음. `java`처럼 `@@`로 시작하는 인자는 `@` 하나로
     * 시작하는 보통 인자이고, `--disable-@files` 뒤의 인자는 파일로 읽지 않음.
     */
    @get:Input
    val testJvmArgumentFiles: Provider<List<String>>
        get() = testJvmArgs.zip(testWorkingDir) { args, workingDir ->
            jvmArgumentFiles(args, workingDir).map { (arg, file) -> "$arg\t${contentHash(file)}" }
        }

    /**
     * 테스트 JVM이 코드로 읽는 `-javaagent` jar와 `-agentpath` 라이브러리마다 인자 그대로의 글과 내용의 해시. 같은 자리의
     * 파일을 바꿔 끼우면 다시 돎.
     *
     * 테스트 클래스패스 밖의 파일은 [testClasspath]가 보지 않아 따로 둠. [testJvmArgs]와 그 `@` 인자 파일 안의 인자를 모두 보고,
     * 상대 경로는 `java`처럼 [testWorkingDir] 기준으로 찾음. [testJvmArgs]의 JaCoCo·Kover 에이전트는 뺌. 그 jar는 빌드
     * 스크립트의 플러그인 버전을 따르고, JaCoCo 플러그인의 것은 [jacocoAgent]로 바꿔 씀.
     */
    @get:Input
    val testJvmAgentFiles: Provider<List<String>>
        get() = testJvmArgs.zip(testWorkingDir) { args, workingDir ->
            val fromFiles = jvmArgumentFiles(args, workingDir).flatMap { (_, file) -> readJvmArgumentFile(file) }
            (args.filterNot(::isCoverageAgent) + fromFiles).mapNotNull { arg ->
                jvmCodeFile(arg)?.let { file -> "$arg\t${contentHash(if (file.isAbsolute) file else File(workingDir, file.path))}" }
            }
        }

    /**
     * `test`의 Kover 에이전트 인자 파일에서 보고서 위치를 뺀 내용. 키는 원래 인자 파일의 경로임.
     *
     * Kover는 JVM 인자를 만들 때 이 파일을 써서 `clean` 뒤 구성 캐시를 다시 쓰는 빌드에는 파일이 없음. 그래서 내용을 구성
     * 단계에 읽어 둠.
     */
    @get:Input
    abstract val koverAgentOptions: MapProperty<String, String>

    /** 일반 test의 커버리지 출력과 분리한 JaCoCo 에이전트. */
    @get:Optional
    @get:Classpath
    abstract val jacocoAgent: RegularFileProperty

    /** Gradle 프로세스의 환경 변수. 실행할 때 읽어서 구성 캐시를 다시 쓰는 빌드에서도 이번 빌드의 값임. */
    @get:Internal
    abstract val processEnvironment: MapProperty<String, String>

    /** 빌드가 `test` 태스크에 넣거나 값을 바꾼 환경 변수. 물려받은 나머지는 [processEnvironment]에서 옴. */
    @get:Internal
    abstract val testEnvironment: MapProperty<String, String>

    /** 값이 바뀌어도 `mutate`를 다시 돌리지 않을 환경 변수의 이름 패턴. 기본 목록에 더해짐. 테스트 JVM은 그대로 받음. */
    @get:Internal
    abstract val ignoredEnvironmentVariables: SetProperty<String>

    /** 빌드가 `test` 태스크에서 뺀 환경 변수의 이름. */
    @get:Internal
    abstract val removedTestEnvironment: SetProperty<String>

    /**
     * 테스트 JVM이 받는 환경 변수의 지문. 환경 변수에 따라 테스트 결과가 달라질 수 있어, 바뀌면 다시 돌도록 입력으로 둠.
     *
     * 값을 그대로 입력으로 두면 토큰 같은 값이 Gradle 실행 기록(`.gradle`)에 평문으로 남음.
     * [SHELL_BOOKKEEPING], [SESSION_ENVIRONMENT_NAMES], [ignoredEnvironmentVariables]에 맞는 이름은 뺌.
     * 빌드가 `test`에 직접 정하거나([testEnvironment]) 뺀([removedTestEnvironment]) 이름은 패턴에 맞아도 늘 셈. 빌드가 고른 값이라 바뀌면 다시 돌아야 함.
     *
     * Gradle 실행 방식([runsGradleTest])이면 별도 빌드가 받는 환경 변수([processEnvironment] 그대로)도 셈. 그 빌드의 빌드
     * 로직(`doFirst` 등)은 `test`가 덮어쓰기 전의 값을 읽을 수 있음. 이 값에서도 같은 패턴에 맞는 이름은 뺌.
     */
    @get:Input
    val testEnvironmentFingerprint: Provider<String>
        get() = processEnvironment.zip(runsGradleTest) { process, gradleTest ->
            // 러너가 실행마다 덮어쓰는 변이체 선택 값은 판정 입력이 아님.
            val ignored = (SESSION_ENVIRONMENT_NAMES + ignoredEnvironmentVariables.get()).map(::nameGlob)
            val chosen = testEnvironment.get().keys + removedTestEnvironment.get()
            fun counted(name: String, chosenByBuild: Boolean) = name != "MUTAKT_MUTANT" &&
                (chosenByBuild || (!SHELL_BOOKKEEPING.matches(name) && ignored.none { it.matches(name) }))
            fun text(values: Map<String, String>) = values.toSortedMap().entries.joinToString("\u0000") { "${it.key}=${it.value}" }
            var text = text(testJvmEnvironment(process).filterKeys { counted(it, it in chosen) })
            if (gradleTest) text += "\u0001" + text(process.filterKeys { counted(it, false) })
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
        }

    /** `test` 태스크의 작업 디렉터리. */
    @get:Internal
    abstract val testWorkingDir: Property<File>

    /** [testWorkingDir]의 경로. 상대 경로로 파일을 읽는 테스트는 이 값에 따라 결과가 달라짐. */
    @get:Input
    val testWorkingDirPath: Provider<String>
        get() = testWorkingDir.map { it.path }

    /**
     * `test` 태스크의 시간 제한. 기준 실행에만 [testMaxParallelForks]를 곱해 둠. 필터가 빼던 테스트까지 돌면 추가로
     * 10배의 여유를 줌. 값이 없을 때만 제한이 없음. 메타데이터에 적는 밀리초 값은 [reportedSettings]가 추적함.
     */
    @get:Internal
    abstract val testTimeout: Property<Duration>

    /** `test` 태스크의 `maxParallelForks`. 기준 실행의 시간 제한에만 씀. */
    @get:Internal
    abstract val testMaxParallelForks: Property<Int>

    /** `test` 태스크의 JUnit Platform 태그·엔진 필터를 러너 옵션으로 옮긴 것. `useTestNG()`이면 그 사실만 담음. */
    @get:Input
    abstract val testFilterArgs: ListProperty<String>

    /** `test` 태스크의 include·exclude를 적용한 테스트 클래스 파일. 돌릴 클래스의 목록은 실행할 때 이 파일로 만듦. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val candidateClassFiles: ConfigurableFileCollection

    /** 적용하지 못하는 `test` 태스크의 `filter` 패턴. 있으면 경고함. */
    @get:Internal
    abstract val ignoredTestFilterPatterns: ListProperty<String>

    /** `test` 태스크의 `forkEvery`. 실행마다 모든 테스트 클래스를 JVM 하나에서 돌려 따르지 못함. 0보다 크면 경고함. */
    @get:Internal
    abstract val testForkEvery: Property<Long>

    /** `test` 태스크가 켜져 있는지. 꺼져 있으면 `test`처럼 테스트를 돌리지 않음. 켜고 끌 때 다시 돌도록 입력으로 둠. */
    @get:Input
    abstract val testTaskEnabled: Property<Boolean>

    @get:Input
    abstract val testDryRun: Property<Boolean>

    @get:Input
    abstract val failOnEmptyDiscovery: Property<Boolean>

    /** 빌드의 루트 디렉터리. 러너는 테스트 클래스패스 중 이 안의 jar도 실행 중에 바뀌는지 지켜봄. */
    @get:Internal
    abstract val rootDir: Property<File>

    /**
     * Gradle 사용자 홈. 러너는 그 안의 의존성 저장소(`caches/modules-2/files-2.1`)에 있고 내용이 이름과 맞는 jar만 복사하지
     * 않음. 나머지 클래스패스는 복사해 테스트가 그 복사본을 읽음([MutaktExtension.snapshotMaxBytes]).
     */
    @get:Internal
    abstract val gradleUserHome: Property<File>

    /** 실행 전에 복사해 둘 테스트 클래스패스의 바이트 상한. [reportedSettings]가 추적함. */
    @get:Internal
    abstract val snapshotMaxBytes: Property<Long>

    /** 실행 전에 복사해 둘 테스트 클래스패스의 파일 수 상한. */
    @get:Internal
    abstract val snapshotMaxFiles: Property<Long>

    /** mutakt 자체 테스트만 쓰는 숨은 설정. 시간 초과 판정을 바꿀 수 있어 입력. */
    @get:Input
    @get:Optional
    abstract val timeoutFloorMillis: Property<Long>

    /** `test` 태스크의 `testClassesDirs`. Gradle 실행 방식에서 별도 빌드가 이 디렉터리의 복사본에서 테스트를 찾음. */
    @get:Internal
    abstract val testClassesDirs: ConfigurableFileCollection

    /**
     * 같은 모듈의 `mutate`가 다른 빌드에서 동시에 돌지 않게 잠그고 돌림([MutateLockFiles]).
     *
     * 두 빌드가 함께 돌면 뒤의 빌드가 앞 빌드의 결과 파일을 지우고, 앞 러너가 읽는 인자 파일과 실행 디렉터리를 덮어쓰거나
     * 지움. 그래서 무엇이든 지우거나 쓰기 전에 태스크 잠금을 잡고, 러너 잠금도 비어 있는지 봄. Gradle이 사라진 뒤 아직 끝나지
     * 않은 러너가 쥔 러너 잠금이 남아 있으면 그 러너의 파일을 건드리지 않고 실패함. 러너는 같은 러너 잠금을 끝날 때까지 쥠.
     * 확인한 뒤 러너를 띄우기 전에 다른 러너가 끼어들 수 없음. `mutate`가 띄우는 러너는 태스크 잠금을 쥔 태스크만 띄우고,
     * 직접 띄운 러너는 같은 태스크 잠금을 잡아야 시작함(러너의 `Main`).
     *
     * 잠금은 OS가 프로세스와 함께 풀어 강제로 끝난 빌드의 잠금은 남지 않음. mutakt끼리만 지키는 잠금이라 일반 컴파일이나
     * 다른 빌드는 막지 않음.
     *
     * POSIX에서는 쥐는 동안 잠금 파일이 지워지거나 바뀔 수 있음. 그러면 다른 실행이 시작했을 수 있어, 러너를 띄우기 전·러너가
     * 끝난 뒤·결과를 내놓기 전후에 태스크 잠금을 확인하고, 잃었으면 내놓은 것을 거두고 실패함. 러너가 도는 동안은 러너가 자기
     * 잠금과 이 태스크 잠금을 지켜보다가 멈춤(러너의 `LockWatch`). 태스크는 띄운 러너를 멈출 수 없어 러너에게 맡김.
     *
     * 잠금이 지키는 것은 [temporaryDir]의 작업 파일(작업 결과 파일·인자 파일·실행 디렉터리)임. 선언한 출력([report]·
     * [notJudged])은 Gradle이 실행 기록이 없을 때(첫 실행, `.gradle`을 지운 뒤 등) 이 메서드보다 먼저 지울 수 있음. 그것은
     * 지난 실행이 내놓은 결과일 뿐이고, 도는 실행은 시작할 때 이미 지운 뒤 다 판정해야 새로 내놓아 그 판정에는 영향이 없음.
     */
    @TaskAction
    fun mutate() {
        // composite의 모든 빌드는 한 데몬 JVM에서 돎. 한 호출 안에서 빌드끼리 mutate가 겹치지 않게 차례를 기다림.
        val current = currentReports.get()
        val target = report.get().asFile
        current.remove(target)
        buildTreeLock().use {
            withMutationLock { runnerLock, taskLock ->
                NestedInputRecords(temporaryDir).use { records -> mutateLocked(runnerLock, taskLock, records) }
            }
        }
        current.add(target)
    }

    /** 이 JVM의 모든 빌드가 나눠 쓰는 잠금을 기다려 잡음. 다른 호출(다른 프로세스)과는 경쟁하지 않음. */
    private fun buildTreeLock(): MutateFileLock {
        val file = File(gradleUserHome.get(), "mutakt/locks/build-tree-${ProcessHandle.current().pid()}.lock")
        file.parentFile.mkdirs()
        var announced = false
        while (true) {
            MutateFileLock.acquire(file)?.let { return it }
            if (!announced) {
                logger.lifecycle("mutakt: waiting for the mutate task of another build in this composite build to finish")
                announced = true
            }
            Thread.sleep(200)
        }
    }

    private fun withMutationLock(action: (runnerLock: File, taskLock: MutateFileLock) -> Unit) {
        val locks = MutateLockFiles(rootDir.get(), temporaryDir)
        val taskLock = MutateFileLock.acquire(locks.task) ?: throw GradleException(
            "mutakt: another mutate of this project is running (lock ${locks.task}); wait for it to finish. " +
                "Its working files in $temporaryDir were not touched.",
        )
        taskLock.use {
            // 다른 러너가 쥐고 있지 않은지만 보고 바로 놓음. 이 태스크가 띄울 러너가 다시 잡음. Gradle이 사라진 뒤 남은
            // 러너는 러너 잠금을, 어떤 러너든 작업 디렉터리의 잠금을 쥐어서 둘 다 봄. 놓은 뒤 새로 시작하는 러너는 없음.
            // 직접 띄운 러너도 지금 이 태스크가 쥔 태스크 잠금을 잡아야 시작함.
            for (runnerLock in listOf(locks.runner, locks.localRunner)) {
                MutateFileLock.acquire(runnerLock)?.close() ?: throw GradleException(
                    "mutakt: a mutakt runner from an earlier or separate run of this project is still running " +
                        "(lock $runnerLock); wait for it to end. Its working files in $temporaryDir were not touched.",
                )
            }
            action(locks.runner, taskLock)
        }
    }

    /** 태스크 잠금을 잃었으면(POSIX에서 잠금 파일이 지워지거나 바뀜) 실패함. 다른 실행이 같은 작업 파일로 시작했을 수 있음. */
    private fun requireHeld(taskLock: MutateFileLock) {
        if (!taskLock.stillHeld()) throw lockLost(taskLock.file)
    }

    /** 태스크 잠금을 쥔 동안만 결과를 내놓음. 내놓는 사이 잃었으면 내놓은 것을 거두고 실패함([MutationOutputs.publishWhile]). */
    private fun publishHeld(publication: MutationOutputs, taskLock: MutateFileLock, nestedInputs: Map<String, String>?) {
        if (!publication.publishWhile(nestedInputs, taskLock::stillHeld)) throw lockLost(taskLock.file)
    }

    /** 잠금을 잃은 실행의 실패. [file]은 잃은 잠금 파일이고, 러너가 자기 잠금을 잃고 알린 뒤 멈췄으면 null. */
    private fun lockLost(file: File?) = GradleException(
        "mutakt: ${file?.let { "the lock file $it" } ?: "a lock file of the mutakt runner (named above)"} was deleted or " +
            "replaced while $path ran, so another mutate or runner may have started on the same files in $temporaryDir. " +
            "This run stopped and left no completed results; do not delete .gradle or run clean while mutate runs.",
    )

    private fun publication() = MutationOutputs(path, projectDir.orNull, defaultOutputDirectory.get().asFile, temporaryDir,
        report.get().asFile, notJudged.get().asFile, runMetadata.get().asFile, MutateLockFiles(rootDir.get(), temporaryDir).outputReceipt,
        failureLog.get().asFile)

    internal fun nestedInputsUnchanged(): Boolean = publication().nestedInputsUnchanged()
    internal fun usesPreviousOutputPaths(): Boolean = publication().usesPreviousPaths()

    private fun protectedCatalogs() = reservedCatalogs.files + listOfNotNull(catalog.orNull?.asFile)

    /** Gradle may delete a newly declared output before the first task action. */
    internal fun verifyOutputOwnership(): Boolean {
        try {
            withMutationLock { _, _ ->
                val outputs = publication()
                outputs.checkDestinations(protectedCatalogs())
                outputs.rememberCheckedLayout()
            }
        } catch (failure: Exception) {
            // Gradle's normal console wraps exceptions from onlyIf without showing their cause.
            logger.error("mutakt: cannot prepare outputs for $path: ${failure.message}")
            throw failure
        }
        return true
    }

    private fun mutateLocked(runnerLock: File, taskLock: MutateFileLock, records: NestedInputRecords) {
        val publication = publication()
        publication.withdraw(protectedCatalogs())
        if (!catalog.isPresent) throw GradleException("mutakt: run with -Pmutakt=true so the code is compiled with mutants")
        val requestedParallel = maxParallelForks.get()
        if (requestedParallel < 1) throw GradleException("mutakt: maxParallelForks must be at least 1, but was $requestedParallel")
        val repeats = failureRepeats.get()
        if (repeats !in 1..5) throw GradleException("mutakt: failureRepeats must be between 1 and 5, but was $repeats")
        // 스위트 훅만 있는 TestNG 클래스처럼 직접 실행이 빠뜨리는 클래스가 있으면 이 값이 구성 단계의 값과 다름.
        val directTestNG = !useGradleTest.get() && testFilterArgs.get().chunked(2).contains(listOf("--test-framework", "testng"))
        val testNG = if (directTestNG) testNGSelection() else null
        val testNGOutside = testNG?.outsideEngine
        val gradleTest = useGradleTest.get() || (autoTestNG.get() && testNGOutside != null)
        val forksPerRun = if (gradleTest) testMaxParallelForks.get() else 1
        val budget = maxConcurrentTestProcesses.orNull
        if (budget != null && budget < forksPerRun) throw GradleException(
            "mutakt: maxConcurrentTestProcesses must be at least $forksPerRun for one test run, but was $budget",
        )
        val parallel = if (budget == null) requestedParallel else minOf(requestedParallel, budget / forksPerRun)
        if (parallel != requestedParallel) logger.lifecycle(
            "mutakt: limiting mutation runs to $parallel ($forksPerRun configured test JVMs per run, process budget $budget)",
        )
        val catalogFile = catalog.get().asFile
        val taskCatalog = catalogFile.readTaskCatalog()
        taskCatalog?.problem?.let { throw GradleException("mutakt: invalid catalog $catalogFile: $it") }
        val mutantCount = taskCatalog?.points?.size ?: 0
        val reportFile = publication.workingReport
        val notJudgedFile = publication.workingReason
        val metadataFile = publication.workingMetadata
        val classNames = if (!gradleTest && testNG != null && !directFrameworkProblem.isPresent) testNG.classes else testClassNames()
        if (mutantCount == 0 || classNames.isEmpty() || !testTaskEnabled.get() || testDryRun.get()) {
            // 판정한 변이체가 0개라는 뜻으로 빈 결과 파일을 남김.
            reportFile.parentFile.mkdirs()
            reportFile.writeText("")
            val mutantsAre = if (mutantCount == 1) "1 mutant is" else "$mutantCount mutants are"
            if (testDryRun.get()) {
                notJudgedFile.writeText("the test task has dryRun enabled, so its tests are not run and $mutantsAre not judged")
            } else if (mutantCount == 0) {
                logger.lifecycle("mutakt: no mutation points found, nothing to test")
            } else if (!testTaskEnabled.get()) {
                // 꺼 둔 테스트는 평소 빌드에서도 돌지 않음. 기기가 있어야 도는 테스트처럼 여기서만 실패하거나 멈출 수 있음.
                notJudgedFile.writeText("the test task is disabled, so its tests are not run and $mutantsAre not judged")
            } else {
                if (testNG != null && failOnEmptyDiscovery.get() && testClassNames().isNotEmpty()) {
                    throw GradleException("mutakt: no tests were discovered, and the test task requires a match")
                }
                // 실패나 0%로 남기지 않음. 다른 모듈의 테스트로 검증하는 코드일 수 있고, 멀티모듈 전체의 실행을 막게 됨.
                notJudgedFile.writeText("no test classes found, so $mutantsAre not judged")
            }
            writeMetadata(metadataFile, catalogFile, taskCatalog, reportFile, notJudgedFile, classNames, parallel, requestedParallel, forksPerRun, budget, gradleTest)
            publishHeld(publication, taskLock, emptyMap())
            return
        }
        val frameworkProblem = directFrameworkProblem.orNull
        if (!gradleTest && (frameworkProblem != null || testClasspath.none(::hasTestEngine))) {
            // 러너는 JUnit Platform으로 테스트를 돌림. JUnit 4와 TestNG 테스트도 그 엔진만 더하면 돎.
            // 붙여 넣으면 바로 받도록 버전까지 적음. 이런 모듈에는 버전을 정해 줄 JUnit BOM이 없고, testng-engine은 BOM에도 없음.
            // JUnit 6은 Java 17 이상에서만 돎. Gradle도 테스트 의존성을 17보다 낮은 Java용으로 고르면 JUnit 6을 받지 않음.
            // 그래서 테스트 JVM이나 그 Java가 17보다 낮으면 JUnit 5 버전을 적음.
            val testJava = javaLauncher.get().metadata.languageVersion.asInt()
            val junit = if (minOf(testJava, testTargetJava.getOrElse(testJava)) < 17) "5.14.5" else "6.1.3"
            val problem = frameworkProblem?.let {
                "direct JUnit execution cannot apply $it configured on ${gradleTestSettings.get().getValue("testTask")}; " +
                    "use testExecution.set(\"auto\") or testExecution.set(\"gradle\")"
            } ?: "no JUnit Platform test engine on the test runtime classpath"
            throw GradleException("mutakt: $problem\n" +
                """
                For direct execution, the engine for your tests must be on the test runtime classpath:
                  JUnit 5 or 6: testImplementation("org.junit.jupiter:junit-jupiter:$junit")
                  JUnit 4, or kotlin("test") without useJUnitPlatform(): testRuntimeOnly("org.junit.vintage:junit-vintage-engine:$junit")
                  TestNG: testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
                """.trimIndent(),
            )
        }
        javaLauncher.get().metadata.let { checkTestJavaVersion(it.languageVersion.asInt(), it.installationPath.asFile.path) }
        if (parallel > 1) {
            logger.warn(
                "mutakt: running up to $parallel test JVMs at once. Tests that share files, ports or databases " +
                    "can make verdicts wrong; see 'Parallel runs' in the mutakt README.",
            )
        }
        val ignoredPatterns = ignoredTestFilterPatterns.get()
        if (ignoredPatterns.isNotEmpty() && !gradleTest) {
            logger.warn("mutakt: the test filter of the test task is not applied, so tests it leaves out run too: $ignoredPatterns")
            if (testTimeout.isPresent) {
                logger.warn("mutakt: the run without mutants gets 10 times the test timeout because tests excluded by the filter run too")
            }
        }
        if (testForkEvery.get() > 0 && !gradleTest) {
            logger.warn("mutakt: forkEvery of the test task is not applied, so all test classes of a run share one JVM")
        }
        val nativeOnly = testExecutionSettings.getOrElse(emptyList()) +
            listOfNotNull(testNGOutside?.let { "TestNG class $it that the testng engine does not run (configuration methods without tests)" })
        if (gradleTest && nativeOnly.isNotEmpty()) {
            logger.lifecycle("mutakt: running the test task in a separate Gradle build for every run because of its ${nativeOnly.joinToString(", ")}")
        } else if (!gradleTest) {
            // forkEvery와 filter는 위에서 이미 알렸음.
            val unapplied = nativeOnly.filterNot { it == "forkEvery" || it == "filter" }
            if (unapplied.isNotEmpty()) logger.warn(
                "mutakt: direct JUnit execution does not apply these settings of the test task: ${unapplied.joinToString(", ")}; " +
                    "use testExecution.set(\"auto\") or testExecution.set(\"gradle\")",
            )
        }
        val classNamesFile = File(temporaryDir, "test-class-names.txt").apply { writeText(classNames.joinToString("\n")) }
        // 테스트 JVM은 사용자 테스트 클래스패스에 러너(TestRunMain·JUnit Launcher)를 더해 띄움.
        val classpathFile = File(temporaryDir, "test-classpath.txt").apply {
            writeText((testClasspath.files + runnerClasspath.files).joinToString("\n"))
        }
        // 인자에는 줄바꿈이 들어갈 수 있어, 인자에 절대 들어갈 수 없는 NUL로 구분함.
        // 변이 실행의 Kover 커버리지는 여기 쌓고 실행마다 비움. 일반 `test`의 파일은 건드리지 않음.
        val koverReports = File(temporaryDir, "kover").apply { deleteRecursively(); mkdirs() }
        var koverAgents = 0
        val isolatedJvmArgs = testJvmArgs.get().map { arg ->
            val koverArgs = koverAgentArgsFile(arg)
            when {
                isJacocoAgent(arg) -> {
                    val original = javaAgentJar(arg).path
                    val path = if (javaAgentJar(arg).name == JACOCO_PLUGIN_AGENT) jacocoAgent.orNull?.asFile?.path ?: original else original
                    val options = arg.substringAfter('=', "").split(',').filter { option ->
                        option.isNotEmpty() && option.substringBefore('=') !in setOf("destfile", "output", "dumponexit", "classdumpdir")
                    }
                    "-javaagent:$path=" + (options + listOf("output=none", "dumponexit=false")).joinToString(",")
                }
                koverArgs != null -> {
                    // 계측 대상(include/exclude)은 원래 인자 파일을 따르고 보고서 위치만 바꿈.
                    val options = koverAgentOptions.get()[koverArgs.path] ?: readKoverAgentOptions(koverArgs).orEmpty()
                    val index = koverAgents++
                    val argsFile = File(temporaryDir, "kover-agent-$index.args")
                    argsFile.writeText("report.file=${File(koverReports, "$index.ic").path}\n$options\n")
                    "-javaagent:${javaAgentJar(arg).path}=file:${argsFile.path}"
                }
                else -> arg
            }
        }
        val jvmArgsFile = File(temporaryDir, "test-jvm-args.txt").apply { writeText(isolatedJvmArgs.joinToString("\u0000")) }
        val gradleConfiguration = if (gradleTest) File(temporaryDir, "gradle-test.properties").also { file ->
            val properties = Properties().apply {
                putAll(gradleTestSettings.get())
                setProperty("nestedInputDirectory", records.directory.path)
                setProperty("maxWorkers", workerLeases.maxWorkerCount.toString())
                fun entries(name: String, values: List<String>) {
                    setProperty("$name.count", values.size.toString())
                    values.forEachIndexed { index, value -> setProperty("$name.$index", value) }
                }
                entries("jvmArg", isolatedJvmArgs)
                // 사용자 init script 뒤에 mutakt의 init script를 더함. 중첩 빌드의 `test`에서 커버리지 도구가 일반 출력을 지우는 동작을 뺌.
                val nestedInit = File(temporaryDir, NESTED_INIT_SCRIPT).apply {
                    writeBytes(MutateTask::class.java.getResourceAsStream("/$NESTED_INIT_SCRIPT")!!.use { it.readBytes() })
                }
                val selection = File(temporaryDir, NESTED_SELECTION_SCRIPT).apply {
                    writeBytes(MutateTask::class.java.getResourceAsStream("/$NESTED_SELECTION_SCRIPT")!!.use { it.readBytes() })
                }
                val userInitScripts = (0 until gradleTestSettings.get()["initScript.count"]!!.toInt()).map { gradleTestSettings.get()["initScript.$it"]!! }
                entries("initScript", userInitScripts + nestedInit.path + selection.path)
                entries("runnerClasspath", runnerClasspath.files.map { it.path })
                entries("testClasspath", testClasspath.files.map { it.path })
                entries("testClassesDir", testClassesDirs.files.map { it.path })
                entries("environment", testJvmEnvironment(processEnvironment.get()).map { (key, value) -> "$key=$value" })
                setProperty("testJava", javaLauncher.get().executablePath.asFile.path)
                setProperty("testWorkingDir", testWorkingDir.get().path)
            }
            file.outputStream().use { properties.store(it, "mutakt Gradle Test settings") }
        } else null
        // 러너는 판정마다 작업 파일에 한 줄씩 덧붙임. 실패하거나 취소된 실행이 일부 판정만 담은 결과 파일을 남기지 않게
        // 다 판정한 뒤에만 결과 파일 자리로 옮김.
        val java = javaLauncher.get().executablePath.asFile
        // 러너가 판정마다 표준 출력에 쓰는 진행 줄을 요약처럼 LIFECYCLE로 남김. 기본값 QUIET이면 `-q`에서도 보임.
        logging.captureStandardOutput(LogLevel.LIFECYCLE)
        logger.lifecycle("mutakt: judging ${mutants(mutantCount)}; initial baseline and mutant runs are followed by failure verification and timeout retries")
        requireHeld(taskLock)
        val result = exec.javaexec {
            it.executable = java.path
            // 테스트 JVM은 러너의 작업 디렉터리와 환경 변수를 물려받음.
            it.workingDir = testWorkingDir.get()
            it.setEnvironment(if (gradleConfiguration != null) processEnvironment.get() else testJvmEnvironment(processEnvironment.get()))
            it.classpath = runnerClasspath
            it.mainClass.set("dev.mutakt.runner.MainKt")
            it.args(
                "--catalog", catalogFile.path,
                "--report", reportFile.path,
                "--failure-log", publication.workingFailures.path,
                "--failure-log-checksum", publication.workingFailureChecksum.path,
                "--not-judged", notJudgedFile.path,
                "--test-class-names-file", classNamesFile.path,
                "--classpath-file", classpathFile.path,
                "--jvm-args-file", jvmArgsFile.path,
                "--java", java.path,
                "--work-dir", temporaryDir.path,
                "--lock-file", runnerLock.path,
                // 러너가 이 태스크 잠금도 지켜봄. 잠근 뒤 쓴 값이 그 이름의 파일에 그대로인지 봄.
                "--task-lock-file", taskLock.file.path,
                "--task-lock-token", taskLock.token,
                "--root-dir", rootDir.get().path,
                "--gradle-user-home", gradleUserHome.get().path,
                "--snapshot-max-bytes", snapshotMaxBytes.get().toString(),
                "--snapshot-max-files", snapshotMaxFiles.get().toString(),
                "--max-parallel-forks", parallel.toString(),
                "--log-charset", logCharset.get(),
                "--failure-repeats", repeats.toString(),
            )
            it.args(testFilterArgs.get())
            it.args("--fail-on-empty-discovery", failOnEmptyDiscovery.get().toString())
            timeoutFloorMillis.orNull?.let { floor -> it.args("--timeout-floor-millis", floor.toString()) }
            gradleConfiguration?.let { config -> it.args("--gradle-test-configuration", config.path) }
            it.isIgnoreExitValue = true
            testTimeout.orNull?.takeUnless { gradleTest }?.let { limit ->
                val millis = try { limit.toMillis() } catch (_: ArithmeticException) { Long.MAX_VALUE }
                it.args("--test-timeout-millis", millis.toString())
                it.args("--test-max-parallel-forks", testMaxParallelForks.get().toString())
                if (ignoredPatterns.isNotEmpty()) it.args("--test-filter-timeout-multiplier", "10")
            }
        }
        requireHeld(taskLock)
        if (result.exitValue == RUNNER_LOCK_LOST) throw lockLost(null)
        if (result.exitValue != 0) throw GradleException("mutakt runner failed with exit code ${result.exitValue}")
        writeMetadata(metadataFile, catalogFile, taskCatalog, reportFile, notJudgedFile, classNames, parallel,
            requestedParallel, forksPerRun, budget, gradleTest, if (gradleTest) emptyList() else nativeOnly)
        publishHeld(publication, taskLock, if (gradleTest) records.merge() else null)
    }

    /**
     * 이번 실행의 메타데이터를 [metadataFile]에 적음. 환경 변수·시스템 프로퍼티·JVM 인자·명령줄·테스트 출력은 적지 않고,
     * 정확히 알 수 없는 값은 `unknown`으로 둠.
     */
    private fun writeMetadata(
        metadataFile: File,
        catalogFile: File,
        taskCatalog: TaskCatalog?,
        reportFile: File,
        notJudgedFile: File,
        classNames: List<String>,
        parallel: Int,
        requestedParallel: Int,
        forksPerRun: Int,
        budget: Int?,
        gradleTest: Boolean,
        unappliedTestSettings: List<String> = emptyList(),
    ) {
        val base = projectDir.orNull
        fun shown(file: File) = projectRelativePath(file, base)
        val result = readTaskResult(path, taskCatalog, reportFile, notJudgedFile)
        val rows = result.rows
        val reason = result.reason
        val sourceFiles = taskCatalog?.points?.values?.map { it.file }?.distinct()?.size?.toString() ?: METADATA_UNKNOWN
        val sourceBase = sourceProjectDir.orNull ?: base
        val scopeFile = catalogFile.resolveSibling("scope.tsv")
        val javaVersion = try { javaLauncher.get().metadata.languageVersion.asInt().toString() } catch (_: Exception) { METADATA_UNKNOWN }
        val settings = reportedSettings
        val entries = listOf(
            "schema" to "1",
            "task" to path,
            "status" to result.status,
            "execution_mode" to if (gradleTest) "gradle" else "junit",
            "test_task_enabled" to testTaskEnabled.get().toString(),
            "test_dry_run" to testDryRun.get().toString(),
            "test_java_version" to javaVersion,
            "requested_parallel_runs" to requestedParallel.toString(),
            "effective_parallel_runs" to parallel.toString(),
            "test_jvms_per_run" to forksPerRun.toString(),
            "max_concurrent_test_processes" to (budget?.toString() ?: "none"),
            "test_timeout_millis" to if (gradleTest) METADATA_UNKNOWN else settings.getValue("configured_test_timeout_millis"),
            "timeout_rule" to TIMEOUT_RULE,
            "failure_repeats" to failureRepeats.get().toString(),
            "failure_log" to if (publication().workingFailures.isFile) shown(failureLog.get().asFile) else "none",
            "failure_log_policy" to "structured-v1",
            "diagnostic_bytes_per_attempt" to DIAGNOSTIC_ATTEMPT_BYTES.toString(),
            "failure_log_max_bytes" to FAILURE_LOG_BYTES.toString(),
            "crash_log_max_files" to CRASH_LOG_LIMIT.toString(),
            "test_filter_args" to testFilterArgs.get().joinToString(" "),
            "ignored_test_filter_patterns" to if (gradleTest) "0" else settings.getValue("configured_test_filter_patterns"),
            "unapplied_test_settings" to unappliedTestSettings.joinToString(", ") {
                if (it.startsWith("TestNG class ")) "TestNG class selection" else it.substringBefore(" (")
            }.ifEmpty { "none" },
            "test_class_count" to classNames.size.toString(),
            "test_classes" to classNames.take(METADATA_CLASS_NAME_LIMIT).joinToString(",") +
                if (classNames.size > METADATA_CLASS_NAME_LIMIT) ",..." else "",
            "source_files_with_mutants" to sourceFiles,
            "scope_file" to if (scopeFile.isFile) projectRelativePath(scopeFile, sourceBase) else "none",
            "catalog" to if (catalogFile.isFile) shown(catalogFile) else "none",
            "report" to shown(report.get().asFile),
            "not_judged_reason" to reason.orEmpty(),
        ) + settings.toList() + reportRelationship(taskCatalog, rows, reason).entries + scopeEntries(
            taskCatalog?.points?.values.orEmpty().map { it.operator }, excludedSourceRoots.get().map(::File), sourceBase,
            variant.orNull, targetProjectPath.orNull, System.getProperty("os.name"), System.getProperty("native.encoding"), logCharset.get(),
            CompilerScope.read(catalogFile, scopeModule.orNull), rows.associate { it[0] to it[4] },
        )
        metadataFile.parentFile.mkdirs()
        metadataFile.writeText(renderRunMetadata(entries))
    }

    /**
     * 돌릴 테스트 클래스의 이름. 익명 클래스와 `module-info`는 `test` 태스크의 테스트 스캐너처럼 뺌. `@Nested` 클래스처럼
     * 바깥 클래스를 통해서만 도는 클래스는 테스트 JVM이 클래스를 읽어 뺌(러너의 `TestRunMain`). 조건은 Gradle이 JUnit
     * Platform과 JUnit 4로 돌릴 때와 같음. `useTestNG()`의 `test`는 안쪽 클래스도 따로 돌려 빼지 않음.
     *
     * 순서도 그 스캐너와 같음. 디렉터리마다 파일을 하위 디렉터리보다 먼저 이름 순으로 훑어, 순서에 기대는 테스트도
     * `test`에서처럼 돎.
     */
    private fun testClassNames(): List<String> {
        val names = mutableListOf<String>()
        candidateClassFiles.asFileTree.visit(object : EmptyFileVisitor(), ReproducibleFileVisitor {
            // 이 값이 참일 때만 Gradle이 이름 순으로 훑음. 아니면 운영체제가 디렉터리를 읽어 주는 순서임.
            override fun isReproducibleFileOrder() = true

            override fun visitFile(file: FileVisitDetails) {
                val name = file.relativePath.pathString.removeSuffix(".class").replace('/', '.')
                val isClass = file.name.endsWith(".class") && file.name != "module-info.class"
                if (isClass && !ANONYMOUS_CLASS.matches(name)) names += name
            }
        })
        return names
    }

    /**
     * `useTestNG()`의 `test`가 고른 클래스와 `testng` 엔진이 빠뜨리는 클래스.
     * 상위 클래스는 테스트 클래스패스에서 찾음(`test`의 탐지와 같음).
     */
    private fun testNGSelection(): TestNGSelection {
        val candidates = linkedMapOf<String, File>()
        candidateClassFiles.asFileTree.visit(object : EmptyFileVisitor(), ReproducibleFileVisitor {
            override fun isReproducibleFileOrder() = true

            override fun visitFile(file: FileVisitDetails) {
                val name = file.relativePath.pathString.removeSuffix(".class")
                if (file.name.endsWith(".class") && file.name != "module-info.class" && !ANONYMOUS_CLASS.matches(name)) {
                    candidates[name] = file.file
                }
            }
        })
        return ClassFileLookup(testClasspath.files.toList()).use { lookup -> gradleTestNGSelection(candidates, lookup::read) }
    }

    /** 테스트 JVM이 받는 환경 변수. Gradle 프로세스의 환경 변수 [process]에 빌드가 `test`에서 바꾼 것을 덧씌움. */
    private fun testJvmEnvironment(process: Map<String, String>) =
        process - removedTestEnvironment.get() + testEnvironment.get()
}

/**
 * `mutate`의 결과 파일을 읽어 점수와 살아남은 변이체를, 판정하지 못했으면 그 까닭을 출력하는 태스크. `mutate`가 끝나면
 * 뒤이어 돎.
 *
 * `mutate`가 UP-TO-DATE로 건너뛰어져도 지난 점수를 보여 주려고 `mutate`와 나눔. 출력을 선언하지 않아 UP-TO-DATE가 되지
 * 않음. `mutate`를 `enabled`·`onlyIf`로 건너뛴 빌드에서는 돌지 않음([CurrentReports]).
 */
@DisableCachingByDefault(because = "Only prints the report of mutate")
abstract class MutateSummaryTask : DefaultTask() {
    @get:Optional @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val failureLog: RegularFileProperty

    @get:Optional @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    abstract val catalog: RegularFileProperty

    @get:Optional @get:Input
    abstract val scopeModule: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val report: RegularFileProperty

    /** 판정하지 못한 까닭을 적은 [MutateTask.notJudged]. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val notJudged: RegularFileProperty

    /** 실행 메타데이터 [MutateTask.runMetadata]. 기록한 분석 범위와 실행 환경을 출력하는 데 씀. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runMetadata: RegularFileProperty

    /** 놓친 변이체를 찍을 때 소스 경로를 이 디렉터리 기준으로 줄임. */
    @get:Internal
    abstract val projectDir: Property<File>

    @TaskAction
    fun summarize() {
        val reportFile = report.get().asFile
        // 결과 파일의 열은 id·연산자·파일·줄·판정·열 번호 순임(러너의 MutationReport 형식).
        val rows = if (reportFile.exists()) reportFile.readLines().filter { it.isNotBlank() }.map { it.split('\t') } else emptyList()
        // 판정한 변이체가 없으면 점수도 없음. 판정하지 못한 변이체가 있으면 그 까닭을 매번 알림.
        val metadata = runMetadata.orNull?.asFile?.takeIf { it.isFile }?.readLines()?.drop(1).orEmpty()
            .associate { it.substringBefore('\t') to it.substringAfter('\t') }
        if (rows.isEmpty()) {
            notJudged.get().asFile.takeIf { it.exists() }?.let { logger.warn("mutakt: ${it.readText()}") }
            showScope(metadata)
            return
        }
        // 점수는 메타데이터와 같은 검증(reportRelationship)으로 정함. 카탈로그와 맞지 않는 결과 파일은 점수를 내지 않음.
        val assessment = reportRelationship(catalog.orNull?.asFile.readTaskCatalog(), rows, null)
        if (assessment.identityProblem != null) {
            logger.warn("mutakt: ${rows.size} report rows, score unavailable (${assessment.identityProblem})")
        } else {
            showVerdicts(rows, assessment.entries.toMap(), metadata)
        }
        logger.lifecycle("mutakt: report at ${reportFile.toURI()}")
        if (metadata["failure_log"]?.let { it != "none" } == true) {
            failureLog.orNull?.asFile?.takeIf { it.isFile }?.let { logger.lifecycle("mutakt: assertion failure log at ${it.toURI()}") }
        }
        showScope(metadata)
    }

    private fun showScope(metadata: Map<String, String>) {
        if (metadata.isEmpty()) return
        scopeSummaryLines(metadata).forEach { logger.lifecycle(it) }
        if (metadata["status"] != "completed") return
        metadata["unapplied_test_settings"]?.takeUnless { it == "none" }?.let {
            logger.warn("mutakt: direct JUnit results omit these Gradle test settings: $it")
        }
        val parallel = metadata["effective_parallel_runs"]?.toIntOrNull() ?: 1
        if (parallel > 1) logger.warn("mutakt: this report used up to $parallel concurrent mutation runs; tests sharing files, ports or databases can affect verdicts")
    }

    private fun showVerdicts(rows: List<List<String>>, relation: Map<String, String>, metadata: Map<String, String>) {
        // 시간 초과도 잡은 것으로 셈.
        val survivors = rows.filter { it[4] == "SURVIVED" }
        val unresolved = rows.filter { it[4] == "CRASHED" || it[4] == "UNSTABLE" }
        val unresolvedNote = if (unresolved.isEmpty()) "" else "${unresolved.size} unresolved, "
        val reason = relation.getValue("score_unavailable_reason")
        val scoreNote = if (reason.isEmpty()) "score ${relation.getValue("score")}"
            else if (unresolved.isNotEmpty() && reason == "${unresolved.size} unresolved results") "${unresolvedNote}score unavailable"
            else "${unresolvedNote}score unavailable ($reason)"
        // 시간 초과는 바쁜 PC에서 CPU를 받지 못한 실행일 수도 있어 살아남은 변이체처럼 따로 보여 줌.
        val timedOut = rows.filter { it[4] == "TIMED_OUT" }
        val timedOutNote = if (timedOut.isEmpty()) "" else ", ${timedOut.size} timed out (counted as killed)"
        logger.lifecycle("mutakt: ${mutants(rows.size)}, ${survivors.size} survived$timedOutNote, $scoreNote")
        val partial = if ((metadata["partial_mutants"]?.toIntOrNull() ?: 0) > 0)
            catalog.orNull?.asFile?.let { CompilerScope.read(it, scopeModule.orNull).partialIds }.orEmpty() else emptySet()
        for (row in rows) {
            if (row[0] in partial) logger.lifecycle("  partial ${row[4]}  ${location(row)}  ${row[1]}  ${row[0]}")
        }
        survivors.filter { it[0] !in partial }.forEach { logger.lifecycle("  survived  ${location(it)}  ${it[1]}") }
        timedOut.filter { it[0] !in partial }.forEach { logger.lifecycle("  timed out  ${location(it)}  ${it[1]}") }
        unresolved.filter { it[0] !in partial }.forEach { logger.lifecycle("  ${it[4].lowercase()}  ${location(it)}  ${it[1]}") }
    }

    /**
     * 결과 파일의 한 줄 [row]가 가리키는 소스 위치. `src/main/kotlin/a/Util.kt:3:31`처럼 프로젝트 기준 경로·줄·열임.
     *
     * 경로는 `Util.kt`처럼 이름이 같은 파일을, 열은 한 줄에 있는 비교들을 가름. 다른 드라이브의 소스처럼 상대 경로로
     * 바꿀 수 없는 파일은 절대 경로로 둠.
     */
    private fun location(row: List<String>): String {
        val path = File(row[2]).relativeToOrSelf(projectDir.get()).invariantSeparatorsPath
        return "$path:${row[3]}:${row[5]}"
    }
}

/** 러너가 도는 가장 낮은 Java. 러너를 11용으로 컴파일함(루트 build.gradle.kts). */
private const val RUNNER_MIN_JAVA = 11

/** 러너가 쥔 잠금 파일을 잃고 멈췄을 때의 종료 코드. 러너의 `EXIT_LOCK_LOST`와 같아야 함. */
private const val RUNNER_LOCK_LOST = 4

/**
 * 테스트를 돌릴 JDK에서 러너가 도는지 확인함.
 *
 * 러너는 테스트 JVM과 같은 JDK에서 돎. 더 낮은 JDK는 러너 클래스를 읽지 못하고 `UnsupportedClassVersionError`와 종료
 * 코드만 남겨서, 러너를 띄우기 전에 찾은 버전과 필요한 버전을 알리고 멈춤.
 */
internal fun checkTestJavaVersion(version: Int, javaHome: String) {
    if (version < RUNNER_MIN_JAVA) {
        throw GradleException(
            "mutakt: the tests run on Java $version ($javaHome), but mutakt needs Java $RUNNER_MIN_JAVA or newer to run them. " +
                "Give the test task or the mutate task a Java $RUNNER_MIN_JAVA or newer toolchain (javaLauncher).",
        )
    }
}

/** 요약에 찍을 분석 범위와 실행 환경. 메타데이터에 없는 값은 `unknown`으로 둠. */
internal fun scopeSummaryLines(values: Map<String, String>): List<String> {
    fun value(key: String) = values[key] ?: METADATA_UNKNOWN
    val task = value("task")
    val target = when (val configured = value("target_project")) {
        "none" -> if (task.startsWith(':')) task.substringBeforeLast(':').ifEmpty { ":" } else METADATA_UNKNOWN
        else -> configured
    }
    return listOf(
        "mutakt: scope: operators with mutants ${value("operators_in_catalog")}; excluded (intentional) ${value("excluded_roots")}",
        "mutakt: scope: catalog coverage only; source coverage ${value("source_coverage")}",
        "mutakt: scope: task $task, source project $target, variant ${value("variant")}",
        "mutakt: environment: test Java ${value("test_java_version")}, host OS ${value("os_name")}, " +
            "execution ${value("execution_mode")}, native encoding ${value("native_encoding")}, log charset setting ${value("log_charset")}",
    ) + if (values["compiler_scope"] == "verified") listOfNotNull(
        "mutakt: scope: ${value("active_operators")} active operators: ${value("operator_contract")}",
        "mutakt: scope: files included=${value("source_files_included")}, excluded=${value("source_files_excluded")}, suppressed=${value("source_files_suppressed")}; suppressed declarations=${value("suppressed_declarations")}",
        "mutakt: scope: ${value("compiler_skipped_code")}, partial=${value("partial_mutants")} (${value("partial_verdicts")})",
        values["scope_file"]?.takeUnless { it in setOf("none", METADATA_EXTERNAL, METADATA_UNKNOWN) }
            ?.let { "mutakt: scope: source details in $it (relative to source project $target)" },
    ) else listOf("mutakt: compiler scope: ${value("compiler_scope")}")
}
