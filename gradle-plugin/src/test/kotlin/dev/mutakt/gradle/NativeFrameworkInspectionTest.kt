package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.Test as GradleTest
import org.gradle.api.tasks.testing.TestFrameworkOptions
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

class NativeFrameworkInspectionTest {
    @TempDir lateinit var dir: File

    class CustomOptions : TestFrameworkOptions()
    abstract class CustomTest : GradleTest() {
        override fun getOptions(): TestFrameworkOptions = CustomOptions()
    }

    @Test
    fun `an unknown test framework is never run through a guessed engine`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.create("custom", CustomTest::class.java)
        assertEquals("unsupported test framework ${CustomOptions::class.java.name}", directFrameworkProblem(test))
    }

    @Test
    fun `native filters require Gradle even before adapter inspection`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        fun task(name: String) = project.tasks.register(name, GradleTest::class.java).get()
        val include = task("include").apply { useJUnit { it.includeCategories("example.Fast") } }
        val exclude = task("exclude").apply { useJUnit { it.excludeCategories("example.Slow") } }
        val groups = task("groups").apply { useTestNG { it.includeGroups("fast") } }
        assertEquals("JUnit 4 categories", directFrameworkProblem(include, checkAdapter = false))
        assertEquals("JUnit 4 categories", directFrameworkProblem(exclude, checkAdapter = false))
        assertEquals("TestNG groups", directFrameworkProblem(groups, checkAdapter = false))
    }

    @Test
    fun `disabling native class discovery requires Gradle even without filters`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        test.useTestNG()
        assertNull(directFrameworkProblem(test, checkAdapter = false))
        test.isScanForTestClasses = false
        assertEquals("scanForTestClasses=false", directFrameworkProblem(test, checkAdapter = false))
    }

    @Test
    fun `an unresolved classpath is deferred to the native test task only when inspecting adapters`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.create("test", GradleTest::class.java)
        test.useJUnit()
        var reads = 0
        test.classpath = project.files(project.provider<File> {
            reads++
            throw GradleException("unavailable dependency")
        })
        assertNull(directFrameworkProblem(test, checkAdapter = false))
        assertEquals(0, reads)
        assertEquals("unresolved test runtime classpath", directFrameworkProblem(test))
        assertEquals(1, reads)
    }

    private val vintage = "org.junit.vintage.engine.VintageTestEngine"

    private fun archive(
        name: String,
        version: String?,
        adapter: Boolean,
        className: String = if (adapter) vintage else "org.junit.Test",
    ): File {
        val file = File(dir, name)
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            if (version != null) mainAttributes[Attributes.Name.IMPLEMENTATION_VERSION] = version
        }
        JarOutputStream(file.outputStream(), manifest).use { jar ->
            fun entry(path: String, text: String) {
                jar.putNextEntry(JarEntry(path))
                jar.write(text.toByteArray())
                jar.closeEntry()
            }
            if (adapter) entry("META-INF/services/org.junit.platform.engine.TestEngine", className)
            entry(className.replace('.', '/') + ".class", "metadata only")
            if (version == null) entry("module-info.class", "not a module descriptor")
        }
        return file
    }

    @Test
    fun `only the verified TestNG adapter version permits a direct run`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        test.useTestNG()
        val engine = "org.junit.support.testng.engine.TestNGTestEngine"
        val api = archive("testng.jar", "7.10.2", adapter = false, className = "org.testng.TestNG")
        test.classpath = project.files(archive("verified.jar", "1.0.6", adapter = true, className = engine), api)
        assertNull(directFrameworkProblem(test))
        test.classpath = project.files(archive("older.jar", "1.0.5", adapter = true, className = engine), api)
        assertEquals("TestNG without a verified 'testng' JUnit Platform engine", directFrameworkProblem(test))
    }

    @Test
    fun `Vintage accepts JUnit 4 at the minimum version and rejects older versions`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.register("test", GradleTest::class.java).get()
        test.useJUnit()
        val engine = archive("vintage.jar", "6.1.3", true)
        val minimum = archive("minimum.jar", "4.12", false)
        val older = archive("older.jar", "4.11", false)
        test.classpath = project.files(engine, minimum, older)
        assertNull(directFrameworkProblem(test))
        test.classpath = project.files(engine, older, minimum)
        assertEquals("JUnit 4 version 4.11 ('junit-vintage' requires 4.12 or newer)", directFrameworkProblem(test))
        test.classpath = project.files(archive("unsupported.jar", "4.0", true), minimum)
        assertEquals("JUnit 4 without a verified 'junit-vintage' JUnit Platform engine", directFrameworkProblem(test))
    }

    @Test
    fun `unreadable metadata does not allow a direct test run`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.create("test", GradleTest::class.java)
        test.useJUnit()
        val badApi = File(dir, "bad-manifest.jar")
        JarOutputStream(badApi.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jar.write("Manifest-Version: 1.0\r\ninvalid header\r\n\r\n".toByteArray())
            jar.closeEntry()
            jar.putNextEntry(JarEntry("org/junit/Test.class"))
            jar.closeEntry()
        }
        test.classpath = project.files(archive("vintage.jar", "5.14.1", true), badApi)
        assertEquals("unreadable JUnit 4 test runtime", directFrameworkProblem(test))
    }

    @Test
    fun `bad module metadata identifies the component that cannot be verified`() {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val test = project.tasks.create("test", GradleTest::class.java)
        test.useJUnit()
        val engine = archive("engine.jar", "5.14.1", true)
        val api = archive("junit.jar", "4.13.2", false)
        fun problem(adapter: File, library: File): String? {
            test.classpath = project.files(adapter, library)
            return directFrameworkProblem(test)
        }
        assertNull(problem(engine, api))
        assertEquals("unknown JUnit 4 adapter version", problem(archive("broken-engine.jar", null, true), api))
        assertEquals("unknown JUnit 4 version", problem(engine, archive("invalid-version.jar", "invalid", false)))
        assertEquals("unknown JUnit 4 version", problem(engine, archive("broken-junit.jar", null, false)))
    }
}
