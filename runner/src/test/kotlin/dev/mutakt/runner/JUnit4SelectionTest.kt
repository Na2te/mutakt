package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import javax.tools.ToolProvider

/**
 * `useJUnit()`의 `test`처럼 JUnit 4 클래스를 고르는지 봄. 테스트 컴파일 클래스패스에만 있는 타입(`testCompileOnly`)은
 * 컴파일한 뒤 클래스 파일을 지워 흉내 냄.
 */
class JUnit4SelectionTest {
    @Test
    fun `a helper whose method returns a compile-only type does not stop the direct run`(@TempDir dir: File) {
        val classes = compile(dir)
        val names = File(dir, "names.txt").apply { writeText("AnswerTest\nOptionalAdapter\n") }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = ForkedTests(
            java = File(ProcessHandle.current().info().command().get()),
            classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File) + classes,
            jvmArgs = listOfNotNull(System.getProperty("mutakt.testCoverageAgent")),
            testRunArgs = listOf(
                "--test-class-names-file", names.path, "--test-framework", "junit4", "--include-engines", "junit-vintage",
            ),
            workDir = work, rootDir = work,
        )
        // 고치기 전에는 OptionalAdapter의 메서드를 리플렉션으로 읽다가 NoClassDefFoundError로 테스트 JVM이 끝났음.
        val result = tests.run("junit4", 60_000)
        val logs = work.walk().filter { it.extension == "log" }.joinToString("\n") { it.readText() }
        assertEquals(RunResult.Finished(succeeded = 1, failed = 0), result, logs)
    }

    @Test
    fun `JUnit 4 classes are selected from their class files like Gradle`(@TempDir dir: File) {
        val classes = compile(dir)
        val runnerClasses = JUnit4SelectionTest::class.java.classLoader
        val classFile = { name: String ->
            File(classes, "$name.class").takeIf { it.isFile }?.readBytes()
                ?: runnerClasses.getResourceAsStream("$name.class")?.use { it.readBytes() }
        }
        fun selected(name: String) = isGradleJUnit4Test(name, classFile)

        assertTrue(selected("AnswerTest"))
        assertFalse(selected("OptionalAdapter"))
        // 클래스 파일은 메서드의 타입을 풀지 않으므로, 컴파일 전용 타입을 쓰는 도우미가 있어도 `@Test`를 봄.
        assertTrue(selected("HelperTypeTest"))
        assertFalse(selected("AbstractBase"))
        assertTrue(selected("InheritsTest"))
        assertTrue(selected("RunWithTest"))
        assertTrue(selected("LegacyCase"))
        assertTrue(selected("InheritsLegacyCase"))
        assertFalse(selected("SuiteOnly"))
        assertFalse(selected("ContractTest"))
        assertTrue(selected("Outer\$StaticNested"))
        assertFalse(selected("Outer\$Inner"))
        // Gradle은 찾지 못한 상위 클래스를 테스트가 아니라고 봄.
        assertFalse(selected("MissingParent"))
        // Gradle은 읽지 못한 클래스 파일을 테스트로 봄. JUnit이 그 오류를 알림.
        assertTrue(isGradleJUnit4Test("Broken") { byteArrayOf(1, 2, 3) })
        // Kotlin이 만든 클래스 파일.
        assertTrue(selected(VolatileVintageNames::class.java.name.replace('.', '/')))
        assertFalse(selected(FailureIdentityTest::class.java.name.replace('.', '/')))
    }

    /** 아래 Java 소스를 컴파일하고 `optional/OptionalFeature`와 `Missing`의 클래스 파일을 지움. */
    private fun compile(dir: File): File {
        val sources = File(dir, "src").apply { mkdirs() }
        val classes = File(dir, "classes-${UUID.randomUUID()}").apply { mkdirs() }
        val files = mapOf(
            "optional/OptionalFeature.java" to "package optional; public interface OptionalFeature {}",
            "Missing.java" to "public class Missing { @org.junit.Test public void inherited() {} }",
            "AnswerTest.java" to "public class AnswerTest { @org.junit.Test public void verifiesAnswer() {} }",
            "OptionalAdapter.java" to
                "public class OptionalAdapter { public static optional.OptionalFeature optionalFeature() { return null; } }",
            "HelperTypeTest.java" to """
                public class HelperTypeTest {
                    @org.junit.Test public void passes() {}
                    public static optional.OptionalFeature helper() { return null; }
                }
            """,
            "AbstractBase.java" to "public abstract class AbstractBase { @org.junit.Test public void inherited() {} }",
            "InheritsTest.java" to "public class InheritsTest extends AbstractBase {}",
            "RunWithTest.java" to "@org.junit.runner.RunWith(org.junit.runners.JUnit4.class) public class RunWithTest {}",
            "LegacyCase.java" to "public class LegacyCase extends junit.framework.TestCase { public void testIt() {} }",
            "InheritsLegacyCase.java" to "public class InheritsLegacyCase extends LegacyCase {}",
            "SuiteOnly.java" to "public class SuiteOnly { public static junit.framework.Test suite() { return null; } }",
            "ContractTest.java" to "public interface ContractTest { @org.junit.Test default void contract() {} }",
            "Outer.java" to """
                public class Outer {
                    public static class StaticNested { @org.junit.Test public void nested() {} }
                    public class Inner { @org.junit.Test public void inner() {} }
                }
            """,
            "MissingParent.java" to "public class MissingParent extends Missing {}",
        ).map { (path, text) -> File(sources, path).apply { parentFile.mkdirs(); writeText(text) } }
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler, "the runner tests need a JDK")
        val status = compiler.run(
            null, null, null, "-classpath", System.getProperty("java.class.path"), "-d", classes.path, *files.map { it.path }.toTypedArray(),
        )
        assertEquals(0, status)
        assertTrue(File(classes, "optional/OptionalFeature.class").delete())
        assertTrue(File(classes, "Missing.class").delete())
        return classes
    }
}
