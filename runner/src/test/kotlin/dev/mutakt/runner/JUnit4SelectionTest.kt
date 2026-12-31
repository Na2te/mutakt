package dev.mutakt.runner

import dev.mutakt.jvm.annotatedHelper
import dev.mutakt.runtime.MutantSwitch.NO_MUTANT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import javax.tools.ToolProvider

class JUnit4HierarchyTest {
    @Test
    fun `a truncated header or unknown tag keeps the unreadable JUnit candidate`() {
        fun selected(bytes: ByteArray) = isGradleJUnit4Test("fixture/Helper") { name ->
            bytes.takeIf { name == "fixture/Helper" }
        }
        assertFalse(selected(annotatedHelper()))
        assertTrue(selected(annotatedHelper().copyOf(6))) // Missing the last two version bytes.
        assertTrue(selected(annotatedHelper(longTag = 0)))
        assertTrue(selected(annotatedHelper(valueTag = '?')))
    }

    @Test
    fun `a root class and a cyclic superclass lookup both end without finding a test`() {
        val root = Any::class.java.getResourceAsStream("/java/lang/Object.class")!!.use { it.readBytes() }
        assertFalse(isGradleJUnit4Test("java/lang/Object") { root })

        val child = java.util.ArrayList::class.java.getResourceAsStream("/java/util/ArrayList.class")!!.use { it.readBytes() }
        val requests = mutableListOf<String>()
        assertFalse(isGradleJUnit4Test("java/util/ArrayList") { name ->
            check(name !in requests) { "revisited $name" }
            requests += name
            child
        })
        assertEquals(listOf("java/util/ArrayList", "java/util/AbstractList"), requests)
    }
}

/**
 * `useJUnit()`의 `test`처럼 JUnit 4 클래스를 고르는지 봄. 테스트 컴파일 클래스패스에만 있는 타입(`testCompileOnly`)은
 * 컴파일한 뒤 클래스 파일을 지워 흉내 냄.
 */
class JUnit4SelectionTest {
    @Test
    fun `only the Enclosed runner owns its static JUnit 4 member classes`(@TempDir dir: File) {
        val names = File(dir, "names.txt")
        val tests = runnerFixtureProcess(
            workDir = dir,
            extraClasspath = listOf(compile(dir)),
            testRunArgs = listOf("--test-class-names-file", names.path, "--include-engines", "junit-vintage"),
        )
        names.writeText("EnclosedGroup\$Member")
        assertEquals(RunResult.NoTestsDiscovered, tests.run(NO_MUTANT, 30_000))

        names.writeText("Outer\$StaticNested\nOtherRunnerGroup\$Member")
        assertEquals(RunResult.Finished(2, 0), tests.run(NO_MUTANT, 30_000))
    }

    @Test
    fun `nested Jupiter tests obey tag filters without Vintage on the classpath`(@TempDir dir: File) {
        val vintageUrl = Class.forName("org.junit.vintage.engine.VintageTestEngine").protectionDomain.codeSource.location
        val vintage = File(vintageUrl.toURI()).canonicalFile
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        val names = File(dir, "names.txt").apply { writeText("Outer\$Tagged") }
        val tests = runnerFixtureProcess(
            workDir = dir,
            runtimeClasspath = classpath.filterNot { it.canonicalFile == vintage },
            extraClasspath = listOf(compile(dir)),
            testRunArgs = listOf(
                "--test-class-names-file", names.path, "--include-engines", "junit-jupiter",
                "--include-tags", "fast,platform", "--exclude-tags", "slow",
            ),
        )
        assertEquals(RunResult.Finished(1, 0), tests.run(NO_MUTANT, 30_000))
    }

    @Test
    fun `a helper whose method returns a compile-only type does not stop the direct run`(@TempDir dir: File) {
        val classes = compile(dir)
        val names = File(dir, "names.txt").apply { writeText("AnswerTest\nOptionalAdapter\n") }
        val work = File(dir, "work").apply { mkdirs() }
        val tests = runnerFixtureProcess(
            workDir = work,
            extraClasspath = listOf(classes),
            testRunArgs = listOf(
                "--test-class-names-file", names.path, "--test-framework", "junit4", "--include-engines", "junit-vintage",
            ),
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
        assertFalse(selected("AnnotatedHelper"), "a helper with annotated methods and constant fields has no JUnit tests")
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
        assertFalse(isGradleJUnit4Test("InheritsTest") { if (it == "AbstractBase") null else classFile(it) })
        // Gradle은 읽지 못한 클래스 파일을 테스트로 봄. JUnit이 그 오류를 알림.
        assertTrue(isGradleJUnit4Test("InheritsTest") { if (it == "AbstractBase") byteArrayOf(1, 2, 3) else classFile(it) })
        assertTrue(isGradleJUnit4Test("Broken") { byteArrayOf(1, 2, 3) })
        assertTrue(selected("MissingCandidate"), "the engine must report a named candidate that disappeared")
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
            "AnnotatedHelper.java" to """
                public class AnnotatedHelper implements java.io.Serializable {
                    private static final long serialVersionUID = 1L;
                    public static final double SCALE = 2.5;

                    @Settings(states = {Thread.State.NEW}, label = @Label("helper"))
                    public void configure() {}
                }
                @interface Settings { Thread.State[] states(); Label label(); }
                @interface Label { String value(); }
            """,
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
                    public static class Tagged {
                        @org.junit.jupiter.api.Test @org.junit.jupiter.api.Tag("fast") void included() {
                            org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class,
                                () -> Class.forName("org.junit.vintage.engine.VintageTestEngine"));
                        }
                        @org.junit.jupiter.api.Test @org.junit.jupiter.api.Tag("platform") @org.junit.jupiter.api.Tag("slow")
                        void slow() { throw new AssertionError("excluded tag ran"); }
                        @org.junit.jupiter.api.Test void untagged() { throw new AssertionError("untagged test ran"); }
                    }
                }
            """,
            "EnclosedGroup.java" to """
                @org.junit.runner.RunWith(org.junit.experimental.runners.Enclosed.class)
                public class EnclosedGroup {
                    public static class Member { @org.junit.Test public void nested() {} }
                }
            """,
            "OtherRunnerGroup.java" to """
                @org.junit.runner.RunWith(org.junit.runners.Suite.class)
                @org.junit.runners.Suite.SuiteClasses({})
                public class OtherRunnerGroup {
                    public static class Member { @org.junit.Test public void nested() {} }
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
