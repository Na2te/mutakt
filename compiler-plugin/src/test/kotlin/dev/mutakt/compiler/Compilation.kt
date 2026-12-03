package dev.mutakt.compiler

import dev.mutakt.testing.IsolatedMutantRuntime
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.JarURLConnection
import java.net.URLClassLoader
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path

/** [compile]이 소스와 결과 클래스를 두는 디렉터리. */
val compileRoot: Path = Path.of("build/tmp/compile").toAbsolutePath()

private val fixtureRuntime = IsolatedMutantRuntime(MutaktCompilerPluginRegistrar::class.java.classLoader)

// mutakt freezes classpath directories before running tests, so their names are not an identifier.
// In a classes build the registrar's bytecode and its service descriptor are in separate roots.
private val compilerPluginPaths: String by lazy {
    val registrar = MutaktCompilerPluginRegistrar::class.java
    val classes = File(registrar.protectionDomain.codeSource.location.toURI())
    val descriptor = "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"
    val service = registrar.classLoader.getResources(descriptor).asSequence().first { resource ->
        resource.openStream().bufferedReader().useLines { lines -> lines.any { it.trim() == registrar.name } }
    }
    val resourceRoot = when (service.protocol) {
        "jar" -> File((service.openConnection() as JarURLConnection).jarFileURL.toURI())
        "file" -> File(service.toURI()).parentFile.parentFile.parentFile
        else -> error("Unsupported compiler plugin service URL: $service")
    }
    listOf(classes, resourceRoot).distinct().joinToString(",") { it.path }
}

/**
 * [source]를 mutakt 플러그인을 건 Kotlin 컴파일러로 컴파일하고, 결과 클래스를 읽는 클래스로더를 돌려줌.
 *
 * 테스트 클래스패스에서 등록 클래스와 서비스 파일의 실제 위치를 찾아 플러그인을 읽음.
 * 컴파일한 소스는 전용 런타임의 `activeMutant`를 쓰므로 컴파일러 자체를 검사하는 바깥 변이도 계속 활성 상태임.
 *
 * 결과 클래스는 돌려준 클래스로더가 나중에 읽어서 여기서 지울 수 없음. 시스템 임시 폴더에 쌓이지 않게 `clean`으로
 * 지워지는 빌드 디렉터리에 둠.
 *
 * @param catalog 주면 이 파일에 변이체 목록을 씀.
 * @param module 주면 변이체 번호 앞에 이 모듈 경로를 붙임.
 * @param exclude 이 디렉터리들 아래의 소스는 변이하지 않게 함.
 * @param output 주면 컴파일러가 낸 경고 등의 출력을 덧붙임.
 * @param arguments 컴파일러에 덧붙일 인자. 예: `-Werror`
 * @param enabled 거짓이면 변이하지 않은 평소 빌드를 만들어 동작을 비교함.
 */
fun compile(
    source: String,
    catalog: File? = null,
    module: String? = null,
    exclude: List<File> = emptyList(),
    output: StringBuilder? = null,
    arguments: List<String> = emptyList(),
    enabled: Boolean = true,
    additionalClasspath: List<File> = emptyList(),
): ClassLoader {
    val root = Files.createDirectories(compileRoot)
    val work = Files.createTempDirectory(root, "source").toFile()
    val src = File(work, "Source.kt").apply { writeText(source) }
    val out = File(work, "out")
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
    val verification = if (arguments.any { it.startsWith("-Xverify-ir=") }) emptyList() else listOf("-Xverify-ir=error")

    val log = ByteArrayOutputStream()
    val exit = K2JVMCompiler().exec(
        PrintStream(log),
        src.path,
        "-d", out.path,
        // 표준 라이브러리는 테스트 클래스패스에 이미 있어서 컴파일러가 따로 찾지 않게 함.
        "-no-stdlib", "-no-reflect",
        "-classpath", (classpath + additionalClasspath.map { it.path }).joinToString(File.pathSeparator),
        "-Xplugin=$compilerPluginPaths",
        "-P", "plugin:$PLUGIN_ID:enabled=$enabled",
        *catalog?.let { pluginOption("catalog", it.path) }.orEmpty(),
        *module?.let { pluginOption("module", it) }.orEmpty(),
        *exclude.flatMap { pluginOption("exclude", it.path).asList() }.toTypedArray(),
        *(arguments + verification).toTypedArray(),
    )
    check(exit == ExitCode.OK) { "Compilation failed:\n$log" }
    output?.append(log.toString())
    return URLClassLoader(arrayOf(out.toURI().toURL()), fixtureRuntime)
}

/** Gradle 플러그인처럼 값을 URL 인코딩해 넘기는 `-P` 옵션. */
private fun pluginOption(name: String, value: String) =
    arrayOf("-P", "plugin:$PLUGIN_ID:$name=${URLEncoder.encode(value, Charsets.UTF_8)}")

/** `Source.kt`의 최상위 함수 [name]을 부름. 최상위 함수는 `SourceKt` 클래스의 static 메서드로 컴파일됨. */
fun ClassLoader.call(name: String, vararg args: Any?): Any? =
    loadClass("SourceKt").methods.single { it.name == name }.invoke(null, *args)

/** 컴파일한 테스트 소스에서 켜진 변이체. */
var activeMutant: String
    get() = fixtureRuntime.active
    set(value) { fixtureRuntime.active = value }
