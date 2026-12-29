package dev.mutakt.gradle

import dev.mutakt.jvm.annotatedHelper
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class TestNGClassFileTest {
    @Test
    fun `a truncated header or unknown tag keeps the unreadable TestNG candidate`(@TempDir dir: File) {
        val file = File(dir, "Helper.class")
        fun selected(bytes: ByteArray): List<String> {
            file.writeBytes(bytes)
            return gradleTestNGSelection(mapOf("fixture/Helper" to file)) { null }.classes
        }
        assertTrue(selected(annotatedHelper()).isEmpty())
        assertEquals(listOf("fixture.Helper"), selected(annotatedHelper().copyOf(6))) // Missing the last two version bytes.
        assertEquals(listOf("fixture.Helper"), selected(annotatedHelper(longTag = 0)))
        assertEquals(listOf("fixture.Helper"), selected(annotatedHelper(valueTag = '?')))
    }
}

class TestFrameworkParityTest {
    @Test
    fun `TestNG selects concrete tests annotated directly or through an abstract superclass`(@TempDir dir: File) {
        val annotation = File(dir, "Test.java").apply {
            writeText("package org.testng.annotations; public @interface Test {}")
        }
        val source = File(dir, "Examples.java").apply {
            writeText("""
                package fixture;
                import org.testng.annotations.Test;
                @Test class Direct { public void check() {} }
                @Test abstract class Base { public void check() {} }
                class Child extends Base {}
                class Helper implements Runnable {
                    static final int COUNT = 3;
                    static final float SCALE = 0.5f;
                    int count;
                    public void run() { count += COUNT; }
                    void forward(Runnable action) { action.run(); }
                }
            """.trimIndent())
        }
        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
        assertEquals(0, compiler.run(null, null, null, "-d", dir.path, annotation.path, source.path))
        val candidates = listOf("fixture/Direct", "fixture/Base", "fixture/Child", "fixture/Helper")
            .associateWith { File(dir, "$it.class") }
        val selected = gradleTestNGSelection(candidates) { null }
        assertEquals(listOf("fixture.Direct", "fixture.Child"), selected.classes)
        assertEquals(null, selected.outsideEngine)
    }

    @Test
    fun `TestNG inherits hooks from the first matching superclass on its classpath`(@TempDir dir: File) {
        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
        val src = File(dir, "src")
        fun source(path: String, code: String) = File(src, path).apply {
            parentFile.mkdirs()
            writeText(code)
        }
        val hook = source("org/testng/annotations/BeforeSuite.java",
            "package org.testng.annotations; public @interface BeforeSuite {}")
        val test = source("org/testng/annotations/Test.java",
            "package org.testng.annotations; public @interface Test {}")
        val child = source("fixture/Child.java", "package fixture; public class Child extends Base {}")
        fun compileParent(name: String, annotation: String): File {
            val parent = source("fixture/Base.java", """
                package fixture;
                @interface Detail { String value(); }
                @interface Meta { Detail[] value(); java.math.RoundingMode mode(); Class<?> type(); }
                public class Base {
                    static final long ID = 0x100000001L;
                    static final double SCALE = 2.5;
                    @Meta(value = {@Detail("a"), @Detail("b")}, mode = java.math.RoundingMode.UP, type = String.class)
                    @org.testng.annotations.$annotation public void check() {}
                    public Runnable callback() { return this::check; }
                }
            """.trimIndent())
            val classes = File(dir, name).apply { mkdirs() }
            assertEquals(0, compiler.run(null, null, null, "-d", classes.path, hook.path, test.path, parent.path, child.path))
            return classes
        }
        val hookClasses = compileParent("hooks", "BeforeSuite")
        val testClasses = compileParent("tests", "Test")
        val hookJar = File(dir, "hooks.jar")
        JarOutputStream(hookJar.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("fixture/Base.class"))
            File(hookClasses, "fixture/Base.class").inputStream().use { it.copyTo(jar) }
            jar.closeEntry()
        }
        val emptyJar = File(dir, "empty.jar")
        JarOutputStream(emptyJar.outputStream()).use { }
        val candidates = mapOf("fixture/Child" to File(hookClasses, "fixture/Child.class"))
        fun select(vararg roots: File) = ClassFileLookup(roots.toList()).use { gradleTestNGSelection(candidates, it::read) }
        val fromHook = select(emptyJar, hookJar, testClasses)
        assertEquals(listOf("fixture.Child"), fromHook.classes)
        assertEquals("fixture.Child", fromHook.outsideEngine)
        val fromTest = select(testClasses, hookJar)
        assertEquals(listOf("fixture.Child"), fromTest.classes)
        assertEquals(null, fromTest.outsideEngine)
        assertTrue(select(emptyJar).classes.isEmpty())

        // A missing class allows the next entry to win. An unreadable first match still shadows it.
        val damaged = File(dir, "damaged.jar")
        damaged.writeBytes(hookJar.readBytes().also { it[0] = 0 }) // Broken local header, intact directory.
        assertTrue(select(damaged, testClasses).classes.isEmpty())
        assertEquals(fromTest.classes, select(emptyJar, testClasses).classes)
    }

    @Test
    fun `replacing an adapter at the same path reselects the mode with configuration cache`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""
            val vintage = configurations.create("vintage") { isTransitive = false }
            dependencies {
                add(vintage.name, "org.junit.vintage:junit-vintage-engine:6.1.3")
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly(files("local-engine.jar"))
            }
            tasks.register<Copy>("copyVintage") { from(vintage); into(layout.buildDirectory.dir("vintage")) }
            tasks.test { useJUnit() }
        """)
        sample.source("src/main/kotlin/Value.kt", "fun value(): Int = 1")
        sample.source("src/test/kotlin/LegacyTest.kt", "class LegacyTest { @org.junit.Test fun smoke() = check(true) }")
        val adapter = File(dir, "local-engine.jar")
        JarOutputStream(adapter.outputStream()).use { }
        sample.gradle("copyVintage").build()
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        fun checkMode(expected: String) {
            sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
            assertTrue("execution_mode\t$expected" in metadata.readLines(), metadata.readText())
        }
        checkMode("gradle")
        File(dir, "build/vintage/junit-vintage-engine-6.1.3.jar").copyTo(adapter, overwrite = true)
        checkMode("junit")
    }

    @ParameterizedTest
    @CsvSource(
        "xml,TestNG suite XML", "dsl,TestNG suite XML", "listener,TestNG listeners", "order,TestNG ordering",
        "parallel,TestNG parallel execution", "threads,TestNG parallel execution",
        "factory,TestNG thread pool factory", "pool,TestNG suite thread pool",
        "policy,TestNG suite settings", "suite,TestNG suite settings", "name,TestNG suite settings",
    )
    fun `native TestNG selection requires the Gradle test task`(option: String, reason: String, @TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.create("test", org.gradle.api.tasks.testing.Test::class.java)
        test.useTestNG { options ->
            when (option) {
                "xml" -> options.suites("suite.xml")
                "dsl" -> options.suiteXmlBuilder()
                "listener" -> options.listeners.add("example.Listener")
                "order" -> options.isPreserveOrder = true
                "parallel" -> options.parallel = "methods"
                "threads" -> options.threadCount = 2
                "factory" -> options.threadPoolFactoryClass = "example.Factory"
                "pool" -> options.suiteThreadPoolSize.set(2)
                "policy" -> options.configFailurePolicy = "continue"
                "suite" -> options.suiteName = "custom suite"
                "name" -> options.testName = "custom test"
            }
        }
        assertEquals(reason, directFrameworkProblem(test))
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit4", "testng"])
    fun `only the selected native framework can kill the mutant`(framework: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val junit = framework == "junit4"
        val library = if (junit) "junit:junit:4.13.2" else "org.testng:testng:7.10.2"
        val adapter = if (junit) "org.junit.vintage:junit-vintage-engine" else "org.junit.support:testng-engine:1.0.6"
        val annotation = if (junit) "org.junit.Test" else "org.testng.annotations.Test"
        val choice = sample.source("framework.txt", if (junit) "default" else "testng")
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().removeSuffix("tasks.test { useJUnitPlatform() }") + """
            dependencies {
                testImplementation("$library")
                testRuntimeOnly("$adapter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            val frameworkChoice = providers.fileContents(layout.projectDirectory.file("framework.txt")).asText.get().trim()
            tasks.test {
                when (frameworkChoice) {
                    "junit4" -> useJUnit()
                    "testng" -> useTestNG()
                    "platform" -> useJUnitPlatform { includeEngines("junit-jupiter") }
                }
                systemProperty("judgeNative", providers.gradleProperty("judgeNative").getOrElse("false"))
            }
            mutakt {
                testExecution.set(providers.gradleProperty("mode").orElse("auto"))
                failureRepeats.set(1)
            }
        """)
        sample.source("src/main/kotlin/Value.kt", "fun value(): Int = 1")
        sample.source("src/test/kotlin/NativeTest.kt", """
            class NativeTest {
                @$annotation fun nativeTest() {
                    check(!java.lang.Boolean.getBoolean("judgeNative") || value() == 1)
                }
            }
        """)
        sample.source("src/test/kotlin/JupiterTest.kt", """
            class JupiterTest {
                @org.junit.jupiter.api.Test fun jupiter() {
                    java.io.File("jupiter-called").appendText("called\n")
                    check(value() == 1)
                }
            }
        """)
        if (junit) {
            // Vintage can invoke a standalone suite(). Gradle's JUnit 4 detector does not select this class.
            sample.source("src/test/java/SuiteOnlyTest.java", """
                public class SuiteOnlyTest {
                    public static junit.framework.Test suite() {
                        throw new AssertionError("Gradle did not select SuiteOnlyTest");
                    }
                }
            """)
        }

        sample.gradle("test").build()
        assertEquals(listOf("TEST-NativeTest.xml"), File(dir, "build/test-results/test").listFiles()!!
            .filter { it.extension == "xml" }.map { it.name })
        fun mutate(mode: String, judge: Boolean) = sample.gradle(
            "mutate", "-Pmutakt=true", "-Pmode=$mode", "-PjudgeNative=$judge", "--configuration-cache",
        ).build()
        val marker = File(dir, "jupiter-called")
        val report = File(dir, "build/mutakt/report.tsv")
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        for (mode in listOf("auto", "gradle", "junit")) {
            if (junit && mode == "junit") choice.writeText("junit4")
            for (judge in listOf(false, true)) {
                mutate(mode, judge)
                assertEquals(if (judge) "KILLED" else "SURVIVED", report.readLines().single().split('\t')[4])
                assertFalse(marker.exists(), "Jupiter ran with $framework in $mode")
                val expectedMode = if (mode == "gradle") "gradle" else "junit"
                assertTrue("execution_mode\t$expectedMode" in metadata.readLines(), metadata.readText())
            }
        }
        // Switch only the framework on the same classpath with the same command and registered inputs.
        mutate("auto", false)
        choice.writeText("platform")
        assertEquals(TaskOutcome.SUCCESS, mutate("auto", false).task(":mutate")?.outcome)
        assertTrue(marker.isFile)
        assertEquals("KILLED", report.readLines().single().split('\t')[4])
    }

    @Test
    fun `direct TestNG discovery respects the test tasks empty selection policy`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("\n" + """
            dependencies {
                testImplementation("org.testng:testng:7.10.2")
                testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test {
                useTestNG()
                failOnNoDiscoveredTests.set(!providers.gradleProperty("allowEmpty").isPresent)
            }
            mutakt { testExecution.set("junit") }
        """.trimIndent())
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        val helper = sample.source("src/test/java/Helper.java", "public class Helper {}")
        val report = File(dir, "build/mutakt/report.tsv")

        sample.gradle("test", "-PallowEmpty").build()
        sample.gradle("mutate", "-Pmutakt=true", "-PallowEmpty").build()
        assertEquals("", report.readText())
        val ordinary = sample.gradle("test").buildAndFail().output
        assertTrue("did not discover any tests" in ordinary, ordinary)
        val strict = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        assertTrue("no tests were discovered, and the test task requires a match" in strict, strict)
        assertFalse(report.exists())

        // With no test classes Gradle skips discovery altogether.
        helper.delete()
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals("", report.readText())
    }

    @Test
    fun `TestNG inheritance judges only the classes selected by ordinary Gradle`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\n" + """
            dependencies {
                testImplementation("org.testng:testng:7.10.2")
                testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test { useTestNG() }
            mutakt { testExecution.set(providers.gradleProperty("mode").orElse("auto")); failureRepeats.set(1) }
        """.trimIndent())
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("src/test/java/Smoke.java", "public class Smoke { @org.testng.annotations.Test public void ordinary() {} }")
        sample.source("src/test/java/AbstractChecks.java", """
            public abstract class AbstractChecks {
                @org.testng.annotations.Test public void inheritedCheck() { org.testng.Assert.assertTrue(FeatureKt.feature()); }
            }
        """)
        sample.source("src/test/java/Child.java", "public class Child extends AbstractChecks {}")
        sample.source("src/test/java/Contract.java", """
            public interface Contract {
                @org.testng.annotations.Test default void inheritedCheck() { org.testng.Assert.assertTrue(FeatureKt.feature()); }
            }
        """)
        sample.source("src/test/java/FromInterface.java", "public class FromInterface implements Contract {}")
        fun ordinary() = sample.gradle("test").build().let {
            File(dir, "build/test-results/test").listFiles()!!.filter { file -> file.extension == "xml" }.map { file -> file.name }.toSet()
        }
        fun verdict(mode: String): String {
            sample.gradle("mutate", "-Pmutakt=true", "-Pmode=$mode", "--configuration-cache").build()
            return File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')[4]
        }
        assertEquals(setOf("TEST-Smoke.xml"), ordinary())
        for (mode in listOf("auto", "junit", "gradle")) assertEquals("SURVIVED", verdict(mode), mode)

        // A class-level annotation on the very same abstract parent makes Gradle select the child.
        val parent = File(dir, "src/test/java/AbstractChecks.java")
        parent.writeText("@org.testng.annotations.Test\n" + parent.readText())
        assertEquals(setOf("TEST-Smoke.xml", "TEST-Child.xml"), ordinary())
        assertEquals("KILLED", verdict("auto"))
    }

    @Test
    fun `auto runs a TestNG class with only suite hooks through the Gradle test task`(@TempDir dir: File) {
        // `test`는 테스트 없이 @BeforeSuite만 있는 클래스도 TestNG에 넘겨 그 훅이 돎. `testng` 엔진은 그 클래스를 고르지 않음.
        val sample = SampleProject(dir, published = true)
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().removeSuffix("tasks.test { useJUnitPlatform() }") + """
            dependencies {
                testImplementation("org.testng:testng:7.10.2")
                testRuntimeOnly("org.junit.support:testng-engine:1.0.6")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test { useTestNG() }
            mutakt { failureRepeats.set(1) }
        """)
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("src/test/java/FeatureTest.java", """
            public class FeatureTest {
                @org.testng.annotations.Test public void checksFeature() {
                    if (!Boolean.getBoolean("review.relaxed")) org.testng.Assert.assertTrue(FeatureKt.feature());
                }
            }
        """)
        val profile = sample.source("src/test/java/SuiteProfile.java", """
            public class SuiteProfile {
                @org.testng.annotations.BeforeSuite public void useRelaxedChecks() { System.setProperty("review.relaxed", "true"); }
            }
        """)
        val report = File(dir, "build/mutakt/report.tsv")
        val metadata = File(dir, "build/mutakt/run-metadata.tsv")
        fun mutate() = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()

        val withHook = mutate()
        assertEquals("SURVIVED", report.readLines().single().split('\t')[4], withHook.output)
        assertTrue("execution_mode\tgradle" in metadata.readLines(), metadata.readText())
        assertTrue("SuiteProfile" in withHook.output, withHook.output)

        // 같은 구성 캐시에서 클래스만 바뀌어도 실행할 때 다시 고름.
        profile.delete()
        val withoutHook = mutate()
        assertEquals("KILLED", report.readLines().single().split('\t')[4], withoutHook.output)
        assertTrue("execution_mode\tjunit" in metadata.readLines(), metadata.readText())
    }

    @Test
    fun `TestNG classes the testng engine skips are found like Gradle's detector`(@TempDir dir: File) {
        // TestNG 주석은 이름만 맞으면 되어 같은 이름의 주석을 만들어 컴파일함.
        val sources = File(dir, "src").apply { mkdirs() }
        listOf("Test", "BeforeSuite", "AfterGroups", "Factory").forEach { name ->
            File(sources, "org/testng/annotations/$name.java").apply { parentFile.mkdirs() }.writeText(
                "package org.testng.annotations; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) " +
                    "public @interface $name {}",
            )
        }
        val classes = mapOf(
            "HookOnly" to "public class HookOnly { @org.testng.annotations.BeforeSuite public void hook() {} }",
            "GroupHookOnly" to "public class GroupHookOnly { @org.testng.annotations.AfterGroups public void hook() {} }",
            "FactoryOnly" to "public class FactoryOnly { @org.testng.annotations.Factory public Object[] make() { return null; } }",
            "HookAndTest" to "public class HookAndTest { @org.testng.annotations.BeforeSuite public void hook() {} " +
                "@org.testng.annotations.Test public void test() {} }",
            "ClassLevelTest" to "@org.testng.annotations.Test public class ClassLevelTest { " +
                "@org.testng.annotations.BeforeSuite public void hook() {} }",
            "AbstractHooks" to "public abstract class AbstractHooks { @org.testng.annotations.BeforeSuite public void hook() {} }",
            "OnAbstractHooks" to "public class OnAbstractHooks extends AbstractHooks {}",
            "OnHookOnly" to "public class OnHookOnly extends HookOnly {}",
            "TestBase" to "public class TestBase { @org.testng.annotations.Test public void test() {} }",
            "HookOnTestBase" to "public class HookOnTestBase extends TestBase { @org.testng.annotations.BeforeSuite public void hook() {} }",
            "Plain" to "public class Plain {}",
        )
        classes.forEach { (name, text) -> File(sources, "$name.java").writeText(text) }
        val output = File(dir, "classes")
        val compiled = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", output.path, *sources.walkTopDown().filter { it.extension == "java" }.map { it.path }.toList().toTypedArray())
        assertEquals(0, compiled)
        fun outside(vararg names: String) = ClassFileLookup(listOf(output)).use { lookup ->
            gradleTestNGSelection(names.associateWith { File(output, "$it.class") }, lookup::read).outsideEngine
        }
        for (name in listOf("HookOnly", "GroupHookOnly", "FactoryOnly")) assertEquals(name, outside("Plain", name))
        // 상위 클래스의 훅도 Gradle이 따라가서 셈. 추상 클래스의 메서드는 Gradle이 보지 않음.
        assertEquals("OnHookOnly", outside("OnHookOnly"))
        assertEquals(null, outside("OnAbstractHooks", "AbstractHooks"))
        // `@Test`가 클래스나 상위 클래스까지 어디든 있으면 엔진이 고름.
        assertEquals(null, outside("HookAndTest", "ClassLevelTest", "HookOnTestBase", "TestBase", "Plain"))
    }

    @ParameterizedTest
    @CsvSource("junit4,4.13.2,false", "junit4,4.11,true", "testng,7.10.2,false", "testng,6.14.2,true")
    fun `auto falls back when the native framework has no compatible adapter`(
        framework: String, version: String, hasAdapter: Boolean, @TempDir dir: File,
    ) {
        val sample = SampleProject(dir, published = true)
        val build = File(dir, "build.gradle.kts")
        val junit = framework == "junit4"
        val library = if (junit) "junit:junit" else "org.testng:testng"
        val adapter = if (junit) "org.junit.vintage:junit-vintage-engine" else "org.junit.support:testng-engine:1.0.6"
        val adapterDependency = if (hasAdapter) "testRuntimeOnly(\"$adapter\")" else ""
        val useFramework = if (junit) "useJUnit()" else "useTestNG()"
        val annotation = if (junit) "org.junit.Test" else "org.testng.annotations.Test"
        build.appendText("""
            dependencies {
                testImplementation("$library:$version") { version { strictly("$version") } }
                $adapterDependency
            }
            tasks.test { $useFramework }
            mutakt { testExecution.set(providers.gradleProperty("mode").orElse("auto")); failureRepeats.set(1) }
        """)
        sample.source("src/main/kotlin/Value.kt", "fun value(): Int = 1")
        sample.source("src/test/kotlin/LegacyTest.kt", "class LegacyTest { @$annotation fun checkValue() = check(value() == 1) }")
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertTrue("execution_mode\tgradle" in File(dir, "build/mutakt/run-metadata.tsv").readLines())
        assertEquals("KILLED", File(dir, "build/mutakt/report.tsv").readLines().single().split('\t')[4])
        val output = sample.gradle("mutate", "-Pmutakt=true", "-Pmode=junit").buildAndFail().output
        assertTrue("testExecution.set(\"gradle\")" in output, output)
        val minimum = if (junit) "4.12" else "6.14.3"
        assertTrue((if (hasAdapter) "requires $minimum" else "without a verified") in output, output)
    }
}
