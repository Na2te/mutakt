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
import java.util.concurrent.TimeUnit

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
}
