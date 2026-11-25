package dev.mutakt.runner

import dev.mutakt.runtime.MutantSwitch.MUTANT_PROPERTY
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.instrument.Instrumentation
import java.lang.management.ManagementFactory
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry

/** [UsesHelperDuringGap]가 처음 부르는 순간에야 읽히는 클래스. */
object GapHelper {
    @JvmStatic
    fun value(): Int = 42
}

/**
 * 다른 빌드가 클래스를 지웠다 같은 바이트로 다시 쓰는 사이에 도는 테스트. 변이체 실행에서 원본 [GapHelper]의 클래스 파일을
 * 지운 채 [GapHelper]를 처음 부르고 같은 바이트로 되돌림. 원본을 읽으면 클래스를 찾지 못해 실패함(잘못된 KILLED).
 * [FrozenClasspathTest]가 띄운 러너에서만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.liveHelper", matches = ".+")
class UsesHelperDuringGap {
    @Test
    fun run() {
        val live = File(System.getProperty("mutakt.test.liveHelper"))
        if (System.getProperty(MUTANT_PROPERTY) == NO_MUTANT) {
            check(GapHelper.value() == 42)
            return
        }
        val bytes = live.readBytes()
        check(live.delete())
        try {
            check(GapHelper.value() == 42)
        } finally {
            live.writeBytes(bytes)
        }
    }
}

/**
 * 복사본에서 도는 테스트가 리소스와 작업 디렉터리 기준 파일을 `test`에서처럼 읽는지 봄. 리소스 URL은 복사본을 가리킴.
 * [FrozenClasspathTest]가 띄운 러너에서만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.copyRoot", matches = ".+")
class ReadsResourcesFromCopy {
    @Test
    fun run() {
        val url = checkNotNull(ReadsResourcesFromCopy::class.java.getResource("/frozen.txt")) { "the resource is missing" }
        check(url.openStream().use { it.readBytes() }.toString(Charsets.UTF_8) == "frozen") { "the resource has other content" }
        val copyRoot = File(System.getProperty("mutakt.test.copyRoot")).canonicalFile
        check(File(url.toURI()).canonicalFile.startsWith(copyRoot)) { "the resource was read from ${url}, not the copy" }
        // 작업 디렉터리 기준 파일은 복사하지 않고 그대로 읽음.
        check(File("relative.txt").readText() == "working directory") { "a file relative to the working directory was not found" }
    }
}

/** [UsesFrozenAgent]가 쓰는 에이전트. 받은 옵션과 자기 jar의 `agent-version.txt`를 시스템 프로퍼티로 남김. 에이전트 jar에만 둠. */
object FrozenTestAgent {
    @JvmStatic
    fun premain(options: String?, instrumentation: Instrumentation?) {
        System.setProperty("mutakt.test.agentOptions", options ?: "")
        val version = FrozenTestAgent::class.java.getResourceAsStream("/agent-version.txt")?.use { String(it.readBytes(), Charsets.UTF_8) }
        System.setProperty("mutakt.test.agentVersion", version ?: "missing")
    }
}

/**
 * 다른 빌드가 `-javaagent` jar를 다시 만드는 사이에 도는 테스트. 기준 실행이 원본 에이전트 jar를 버전 2로 덮어씀. 뒤 실행이
 * 원본을 읽으면 버전 2를 받아 실패함(잘못된 KILLED). [FrozenClasspathTest]가 띄운 러너에서만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.liveAgent", matches = ".+")
class UsesFrozenAgent {
    @Test
    fun run() {
        val options = System.getProperty("mutakt.test.agentOptions")
        check(options == "mode=frozen,out=x=y") { "the agent got the options $options" }
        val version = System.getProperty("mutakt.test.agentVersion")
        check(version == "1") { "the agent was read from the rewritten jar (version $version)" }
        if (System.getProperty(MUTANT_PROPERTY) == NO_MUTANT) {
            // 지우거나 옮기지 않고 같은 자리에 덮어씀. 원본을 연 JVM이 있어도 Windows에서 막히지 않음.
            File(System.getProperty("mutakt.test.liveAgent")).writeBytes(File(System.getProperty("mutakt.test.rebuiltAgent")).readBytes())
        }
    }
}

/**
 * 매니페스트에 `Boot-Class-Path`가 있는 에이전트(프로젝트에 둔 APM 에이전트 등)로 도는 테스트. 그 경로는 에이전트 jar의 자리를
 * 기준으로 풀려 원본 자리에서 읽어야 함. 인자가 그대로이고 jar 옆의 `boot.jar`가 부트 클래스패스에 붙었는지 봄.
 * [FrozenClasspathTest]가 띄운 러너에서만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.vendorAgent", matches = ".+")
class UsesVendorAgent {
    @Test
    fun run() {
        val agents = ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-javaagent:") }
        val expected = "-javaagent:" + System.getProperty("mutakt.test.vendorAgent") + "=vendor"
        check(agents == listOf(expected)) { "the agent argument changed: $agents" }
        check(System.getProperty("mutakt.test.agentOptions") == "vendor") { "the agent did not start" }
        check(ClassLoader.getSystemResource("vendor-boot.txt") != null) { "the Boot-Class-Path next to the agent jar was not loaded" }
    }
}

/**
 * Robolectric처럼 클래스패스의 AGP 테스트 설정을 읽고 그 설정이 가리키는 매니페스트·애셋·리소스 APK를 읽는 테스트. 기준 실행이
 * 그 원본을 버전 2로 바꿈. 뒤 실행이 원본을 읽으면 실패함(잘못된 KILLED). [FrozenClasspathTest]가 띄운 러너에서만 돎.
 */
@EnabledIfSystemProperty(named = "mutakt.test.androidFiles", matches = ".+")
class ReadsAndroidTestConfig {
    @Test
    fun run() {
        val config = Properties()
        checkNotNull(ReadsAndroidTestConfig::class.java.getResourceAsStream("/com/android/tools/test_config.properties")) {
            "the test config is not on the classpath"
        }.use { config.load(it) }
        val read = listOf(
            File(config.getProperty("android_merged_manifest")).readText(),
            File(config.getProperty("android_merged_assets"), "font.txt").readText(),
            File(config.getProperty("android_resource_apk")).readText(),
        )
        check(read == listOf("manifest 1", "asset 1", "apk 1")) { "read $read through $config" }
        check(config.getProperty("android_custom_package") == "com.example") { "the package changed: $config" }
        if (System.getProperty(MUTANT_PROPERTY) == NO_MUTANT) {
            System.getProperty("mutakt.test.androidFiles").split(File.pathSeparator).forEach { File(it).writeText(File(it).readText().replace('1', '2')) }
        }
    }
}

class FrozenClasspathTest {
    @Test
    fun `resources load from the copy and files relative to the working directory still resolve`(@TempDir dir: File) {
        val resources = File(dir, "build/resources/test").apply { mkdirs(); File(this, "frozen.txt").writeText("frozen") }
        val project = File(dir, "project").apply { mkdirs(); File(this, "relative.txt").writeText("working directory") }
        val work = File(dir, "work")
        val inputs = File(dir, "inputs").apply { mkdirs() }
        val report = File(inputs, "report.tsv")
        val classpath = listOf(resources) + System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"), "dev.mutakt.runner.MainKt",
            "--catalog", File(inputs, "catalog.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n:#1\tGT\tAge.kt\t1\t1\n") }.path,
            "--report", report.path,
            "--test-class-names-file", File(inputs, "classes.txt").apply { writeText(ReadsResourcesFromCopy::class.java.name) }.path,
            "--classpath-file", File(inputs, "classpath.txt").apply { writeText(classpath.joinToString("\n")) }.path,
            "--jvm-args-file", File(inputs, "jvm-args.txt").apply { writeText("-Dmutakt.test.copyRoot=${File(work, SNAPSHOT_DIR)}") }.path,
            "--java", ProcessHandle.current().info().command().get(),
            "--work-dir", work.path, "--root-dir", dir.path,
        ).directory(project).redirectErrorStream(true).start()
        val output = runner.inputStream.reader(nativeCharset).use { it.readText() }
        assertTrue(runner.waitFor(120, TimeUnit.SECONDS), output)

        // 기준 실행이 통과해야 판정이 나옴. 리소스나 작업 디렉터리 파일을 읽지 못하면 기준 실행이 실패해 0으로 끝나지 않음.
        assertEquals(0, runner.exitValue(), output)
        assertEquals(listOf("SURVIVED"), report.readLines().filter { it.isNotBlank() }.map { it.split('\t')[4] }, output)
    }

    @Test
    fun `classes deleted and restored with the same bytes during a run do not kill a mutant`(@TempDir dir: File) {
        // 테스트 클래스를 이 모듈의 빌드 디렉터리가 아닌 곳(다른 빌드가 다시 쓰는 출력)에 둠. 이 모듈의 테스트 클래스
        // 디렉터리는 러너의 클래스패스에서 빼서, 원본이 사라지면 다른 데서 찾지 못하게 함.
        val ownTestClasses = File(UsesHelperDuringGap::class.java.protectionDomain.codeSource.location.toURI())
        val live = File(dir, "live-classes")
        for (name in listOf("UsesHelperDuringGap", "GapHelper")) {
            File(ownTestClasses, "dev/mutakt/runner/$name.class").copyTo(File(live, "dev/mutakt/runner/$name.class"))
        }
        val helper = File(live, "dev/mutakt/runner/GapHelper.class")
        val helperBytes = helper.readBytes()
        val classpath = listOf(live) + System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
            .filter { it.canonicalFile != ownTestClasses.canonicalFile }
        val inputs = File(dir, "inputs").apply { mkdirs() }
        val report = File(inputs, "report.tsv")
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"), "dev.mutakt.runner.MainKt",
            "--catalog", File(inputs, "catalog.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n:#1\tGT\tAge.kt\t1\t1\n") }.path,
            "--report", report.path,
            "--test-class-names-file", File(inputs, "classes.txt").apply { writeText(UsesHelperDuringGap::class.java.name) }.path,
            "--classpath-file", File(inputs, "classpath.txt").apply { writeText(classpath.joinToString("\n")) }.path,
            "--jvm-args-file", File(inputs, "jvm-args.txt").apply { writeText("-Dmutakt.test.liveHelper=$helper") }.path,
            "--java", ProcessHandle.current().info().command().get(),
            "--work-dir", File(dir, "work").path, "--root-dir", dir.path,
        ).redirectErrorStream(true).start()
        val output = runner.inputStream.reader(nativeCharset).use { it.readText() }
        assertTrue(runner.waitFor(120, TimeUnit.SECONDS), output)

        assertEquals(0, runner.exitValue(), output)
        assertEquals(listOf("SURVIVED"), report.readLines().filter { it.isNotBlank() }.map { it.split('\t')[4] }, output)
        assertTrue(helper.readBytes().contentEquals(helperBytes), "the test did not restore the original class")
        assertFalse(File(dir, "work/$SNAPSHOT_DIR").exists(), "the classpath copy was left behind")
    }

    @Test
    fun `an agent jar rewritten during the run does not change the verdicts and keeps its options`(@TempDir dir: File) {
        val agent = agentJar(File(dir, "agent/build/libs/agent.jar"), "agent-version.txt" to "1")
        val rebuilt = agentJar(File(dir, "rebuilt/agent.jar"), "agent-version.txt" to "2")

        val (output, statuses) = judge(
            dir, UsesFrozenAgent::class.java, listOf(liveClasses(dir, UsesFrozenAgent::class.java)) + runnerClasspath(),
            listOf("-javaagent:$agent=mode=frozen,out=x=y", "-Dmutakt.test.liveAgent=$agent", "-Dmutakt.test.rebuiltAgent=$rebuilt"),
        )

        assertEquals(listOf("SURVIVED"), statuses, output)
        assertTrue(agent.readBytes().contentEquals(rebuilt.readBytes()), "the run without mutants did not rewrite the agent")
        assertFalse(File(dir, "work/$SNAPSHOT_DIR").exists(), "the classpath copy was left behind")
    }

    @Test
    fun `an agent jar with a manifest Boot-Class-Path is read in place with its argument and the run goes on`(@TempDir dir: File) {
        val vendor = File(dir, "project/vendor")
        val agent = agentJar(File(vendor, "agent.jar"), attributes = mapOf("Boot-Class-Path" to "boot.jar"))
        JarOutputStream(File(vendor, "boot.jar").outputStream()).use { jar ->
            jar.putNextEntry(ZipEntry("vendor-boot.txt"))
            jar.write("boot".toByteArray())
            jar.closeEntry()
        }

        val (output, statuses) = judge(
            dir, UsesVendorAgent::class.java, listOf(liveClasses(dir, UsesVendorAgent::class.java)) + runnerClasspath(),
            listOf("-javaagent:$agent=vendor", "-Dmutakt.test.vendorAgent=$agent"),
        )

        assertEquals(listOf("SURVIVED"), statuses, output)
    }

    @Test
    fun `files the Android test config names are read from copies and the original config is left alone`(@TempDir dir: File) {
        val project = File(dir, "project")
        val intermediates = File(project, "app/build/intermediates")
        val manifest = File(intermediates, "packaged_manifests/AndroidManifest.xml").apply { parentFile.mkdirs(); writeText("manifest 1") }
        val assets = File(intermediates, "assets/mergeDebugUnitTestAssets").apply { mkdirs() }
        val asset = File(assets, "font.txt").apply { writeText("asset 1") }
        val apk = File(intermediates, "apk_for_local_test/apk-for-local-test.ap_").apply { parentFile.mkdirs(); writeText("apk 1") }
        val configDir = File(intermediates, "unit_test_config_directory/out")
        val config = File(configDir, "com/android/tools/test_config.properties").apply { parentFile.mkdirs() }
        config.outputStream().use { out ->
            Properties().apply {
                setProperty("android_merged_manifest", manifest.path)
                setProperty("android_merged_assets", assets.path)
                setProperty("android_resource_apk", apk.path)
                setProperty("android_custom_package", "com.example")
            }.store(out, null)
        }
        val configBytes = config.readBytes()

        val (output, statuses) = judge(
            dir, ReadsAndroidTestConfig::class.java,
            listOf(liveClasses(dir, ReadsAndroidTestConfig::class.java), configDir) + runnerClasspath(),
            listOf("-Dmutakt.test.androidFiles=${listOf(manifest, asset, apk).joinToString(File.pathSeparator)}"),
            rootDir = project,
        )

        assertEquals(listOf("SURVIVED"), statuses, output)
        assertEquals("manifest 2", manifest.readText(), "the run without mutants did not rewrite the originals")
        assertTrue(configBytes.contentEquals(config.readBytes()), "the original test config was changed")
    }

    /** 이 모듈의 테스트 클래스 디렉터리. [runnerClasspath]에서 빼서 원본이 다른 데서 읽히지 않게 함. */
    private val ownTestClasses = File(FrozenClasspathTest::class.java.protectionDomain.codeSource.location.toURI())

    /** [ownTestClasses]를 뺀 이 JVM의 클래스패스. 러너와 JUnit이 들어 있음. */
    private fun runnerClasspath() = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        .filter { it.canonicalFile != ownTestClasses.canonicalFile }

    /**
     * [FrozenTestAgent]를 띄우는 에이전트 jar. [entries]는 jar에, [attributes]는 매니페스트에 더함. 에이전트 클래스는 이 jar에만
     * 있음([runnerClasspath]가 뺌). 클래스패스에 같은 클래스가 있으면 JVM이 그쪽을 읽어 jar의 내용이 보이지 않음.
     */
    private fun agentJar(file: File, vararg entries: Pair<String, String>, attributes: Map<String, String> = emptyMap()) = file.apply {
        parentFile.mkdirs()
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name("Premain-Class")] = FrozenTestAgent::class.java.name
            attributes.forEach { (name, value) -> mainAttributes[Attributes.Name(name)] = value }
        }
        JarOutputStream(outputStream(), manifest).use { jar ->
            jar.putNextEntry(ZipEntry("dev/mutakt/runner/FrozenTestAgent.class"))
            jar.write(File(ownTestClasses, "dev/mutakt/runner/FrozenTestAgent.class").readBytes())
            jar.closeEntry()
            entries.forEach { (name, text) ->
                jar.putNextEntry(ZipEntry(name))
                jar.write(text.toByteArray())
                jar.closeEntry()
            }
        }
    }

    /** [testClass]의 클래스 파일만 담은 디렉터리. 테스트 JVM이 테스트 클래스를 여기서 찾음. */
    private fun liveClasses(dir: File, testClass: Class<*>) = File(dir, "live-classes").also { live ->
        val path = testClass.name.replace('.', '/') + ".class"
        File(ownTestClasses, path).copyTo(File(live, path))
    }

    /** 변이체 하나를 [testClass]로 판정하는 러너를 띄워 출력과 판정을 돌려줌. 러너는 0으로 끝나야 함. */
    private fun judge(
        dir: File, testClass: Class<*>, classpath: List<File>, jvmArgs: List<String>, rootDir: File = dir,
    ): Pair<String, List<String>> {
        val inputs = File(dir, "inputs").apply { mkdirs() }
        val report = File(inputs, "report.tsv")
        val runner = ProcessBuilder(
            ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"), "dev.mutakt.runner.MainKt",
            "--catalog", File(inputs, "catalog.tsv").apply { writeText("id\toperator\tfile\tline\tcolumn\n:#1\tGT\tAge.kt\t1\t1\n") }.path,
            "--report", report.path,
            "--test-class-names-file", File(inputs, "classes.txt").apply { writeText(testClass.name) }.path,
            "--classpath-file", File(inputs, "classpath.txt").apply { writeText(classpath.joinToString("\n")) }.path,
            "--jvm-args-file", File(inputs, "jvm-args.txt").apply { writeText(jvmArgs.joinToString("\u0000")) }.path,
            "--java", ProcessHandle.current().info().command().get(),
            "--work-dir", File(dir, "work").path, "--root-dir", rootDir.path,
        ).redirectErrorStream(true).start()
        val output = runner.inputStream.reader(nativeCharset).use { it.readText() }
        assertTrue(runner.waitFor(120, TimeUnit.SECONDS), output)
        assertEquals(0, runner.exitValue(), output)
        return output to report.readLines().filter { it.isNotBlank() }.map { it.split('\t')[4] }
    }
}
