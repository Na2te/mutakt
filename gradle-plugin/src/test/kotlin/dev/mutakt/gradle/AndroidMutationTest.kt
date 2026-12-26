package dev.mutakt.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

@Tag("android")
class AndroidMutationTest {
    @ParameterizedTest
    @CsvSource("9.2.1, 2.4.21", "9.4.1, 2.4.21", "9.4.1, 2.5.0", "9.5.3, 2.5.0")
    fun `Android inline Kotlin and Java use isolated mutants without changing the AAR`(
        agp: String, kotlin: String, @TempDir dir: File,
    ) {
        prepareExample(dir)
        if (agp == "9.2.1") {
            val jdk17 = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk17 != null, "requires JDK 17 for the minimum-Java Android check")
            File(dir, "gradle.properties").writeText("org.gradle.java.home=${jdk17.replace('\\', '/')}\n")
        }
        fun gradle(vararg args: String) = androidGradle(dir, agp, "-PkotlinVersion=$kotlin", *args)
        val ordinary = gradle("testDebugUnitTest", "bundleDebugAar")
        assertNull(ordinary.task(":compileMutaktDebugKotlin"), ordinary.output)
        assertFalse(File(dir, "build/mutakt/debug/catalog/mutants.tsv").exists())
        val ordinaryReports = ordinaryReportFiles(dir)
        assertTrue(ordinaryReports.isNotEmpty())
        val aar = File(dir, "build/outputs/aar/mutakt-android-example-debug.aar")
        val original = classFromAar(aar, "example/mutakt/AgeKt.class")
        assertFalse(original.toString(Charsets.ISO_8859_1).contains("MutantSwitch"))
        val args = arrayOf("mutateDebug", "bundleDebugAar", "-Pmutakt=true", "--build-cache", "--info")
        val result = gradle(*args)
        assertEquals(TaskOutcome.SUCCESS, result.task(":compileMutaktDebugKotlin")?.outcome)
        val report = File(dir, "build/mutakt/debug/report.tsv").readLines()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), report.map { it.split('\t')[4] })
        assertTrue(report[0].contains("example.mutakt.AgeTest#adult"), report[0])
        assertArrayEquals(original, classFromAar(aar, "example/mutakt/AgeKt.class"))
        assertEquals(ordinaryReports.keys, ordinaryReportFiles(dir).keys)
        ordinaryReports.forEach { (name, bytes) -> assertArrayEquals(bytes, File(dir, name).readBytes(), name) }
        assertTrue(File(dir, "build/mutakt/debug/classes/example/mutakt/AgeKt.class").readBytes()
            .toString(Charsets.ISO_8859_1).contains("MutantSwitch"))
        val compilerDir = File(dir, "build/mutakt/debug/catalog")
        assertTrue("kotlin\t-\t-\t$kotlin\t-" in File(compilerDir, "scope.tsv").readLines())
        fun hashes() = listOf("mutants.tsv", "scope.tsv", "scope.sha256").associateWith {
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(File(compilerDir, it).readBytes()))
        }
        fun summaries(output: String) = output.lineSequence().filter { it.startsWith("mutakt: scope:") }.toList()
        val compiled = hashes()
        val summary = summaries(result.output)
        assertTrue("mutakt: scope: task :mutateDebug, source project :, variant debug" in summary, result.output)
        assertTrue(summary.any { "11 active operators" in it }, result.output)
        val repeat = gradle(*args)
        assertTrue(repeat.output.contains("Configuration cache entry reused"), repeat.output)
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":mutateDebug")?.outcome, repeat.output)
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":compileMutaktDebugKotlin")?.outcome)
        assertEquals(compiled, hashes())
        assertEquals(summary, summaries(repeat.output))
        assertTrue(File(compilerDir, "scope.tsv").delete())
        val repaired = gradle(*args)
        assertTrue(repaired.task(":compileMutaktDebugKotlin")?.outcome in setOf(TaskOutcome.FROM_CACHE, TaskOutcome.SUCCESS), repaired.output)
        assertEquals(compiled, hashes())
        assertEquals(summary, summaries(repaired.output))
        assertTrue(compilerDir.deleteRecursively())
        val restored = gradle(*args)
        assertEquals(TaskOutcome.FROM_CACHE, restored.task(":compileMutaktDebugKotlin")?.outcome, restored.output)
        assertEquals(compiled, hashes())
        assertEquals(summary, summaries(restored.output))
    }

    @ParameterizedTest
    @CsvSource("9.4.1, 2.4.21", "9.5.3, 2.5.0")
    fun `application flavors keep distinct catalogs and unmodified APKs`(
        agp: String, kotlin: String, @TempDir dir: File,
    ) {
        prepareExample(dir)
        for (name in listOf("settings.gradle.kts", "build.gradle.kts")) {
            val file = File(dir, name)
            file.writeText(file.readText().replace("com.android.library", "com.android.application"))
        }
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("defaultConfig { minSdk = 23 }",
            "defaultConfig { minSdk = 23; applicationId = \"example.mutakt\" }") + """

            android {
                flavorDimensions += "tier"
                productFlavors {
                    create("free") { dimension = "tier" }
                    create("paid") { dimension = "tier" }
                }
            }
            tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
                environment("MUTAKT_ANDROID_ENV", "configured")
                doFirst { systemProperty("mutakt.android.hook", "ready") }
            }
        """)
        File(dir, "src/main/AndroidManifest.xml").writeText("<manifest><application /></manifest>")
        for (flavor in listOf("free", "paid")) {
            File(dir, "src/$flavor/kotlin/example/mutakt/Flavor.kt").apply {
                parentFile.mkdirs()
                writeText("package example.mutakt\ninternal fun flavorName() = \"$flavor\"\n")
            }
        }
        val tests = File(dir, "src/test/kotlin/example/mutakt/AgeTest.kt")
        tests.writeText(tests.readText().replace("BuildConfig.LIBRARY_PACKAGE_NAME", "BuildConfig.APPLICATION_ID")
            .replace("assertTrue(isAdult(30))", """
                assertTrue(isAdult(30))
                assertEquals(BuildConfig.FLAVOR, flavorName())
                assertEquals("configured", System.getenv("MUTAKT_ANDROID_ENV"))
                assertEquals("ready", System.getProperty("mutakt.android.hook"))
            """))
        fun gradle(vararg args: String) = androidGradle(dir, agp, "-PkotlinVersion=$kotlin", *args)
        gradle("testFreeDebugUnitTest", "testPaidDebugUnitTest", "assembleFreeDebug", "assemblePaidDebug")
        val apks = File(dir, "build/outputs/apk").walkTopDown().filter { it.extension == "apk" }.toList()
        assertEquals(2, apks.size)
        val originals = apks.associateWith { it.readBytes() }
        val mutated = gradle("mutateFreeDebug", "mutatePaidDebug", "assembleFreeDebug", "assemblePaidDebug", "-Pmutakt=true")
        for (variant in listOf("FreeDebug", "PaidDebug")) {
            assertNotNull(mutated.task(":compileMutakt${variant}Kotlin"), mutated.output)
        }
        for (flavor in listOf("free", "paid")) {
            val variant = "${flavor}Debug"
            val report = File(dir, "build/mutakt/$variant/report.tsv").readLines()
            assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), report.map { it.split('\t')[4] })
            assertTrue(report.all { it.startsWith("::$variant#") }, report.toString())
            val scope = File(dir, "build/mutakt/$variant/catalog/scope.tsv").readLines()
            assertTrue("module\t-\t-\t::$variant\t-" in scope)
            assertTrue("kotlin\t-\t-\t$kotlin\t-" in scope)
            assertTrue("compiler_scope\tverified" in File(dir, "build/mutakt/$variant/run-metadata.tsv").readText())
        }
        originals.forEach { (apk, bytes) ->
            assertArrayEquals(bytes, apk.readBytes(), apk.path)
            ZipFile(apk).use { archive ->
                archive.entries().asSequence().filter { it.name.endsWith(".dex") }.forEach { entry ->
                    val dex = archive.getInputStream(entry).use { it.readBytes().toString(Charsets.ISO_8859_1) }
                    assertFalse(dex.contains("dev/mutakt/runtime/MutantSwitch"), "Mutation runtime leaked into $apk")
                }
            }
        }
    }

    @Test
    fun `Android variant and same-named JVM child aggregate distinct mutants`(@TempDir dir: File) {
        val app = File(dir, "app")
        prepareExample(app)
        File(app, "settings.gradle.kts").copyTo(File(dir, "settings.gradle.kts"))
            .appendText("\ninclude(\":app\", \":app:debug\")\n")
        File(dir, "build.gradle.kts").writeText("""
            plugins {
                kotlin("jvm") version "2.4.21" apply false
                id("com.android.library") apply false
                id("io.github.na2te.mutakt") apply false
            }
        """.trimIndent())
        val vintage = """
            dependencies { testRuntimeOnly("org.junit.vintage:junit-vintage-engine:6.1.3") }
            mutakt { testExecution.set("junit") }
        """.trimIndent()
        File(app, "build.gradle.kts").appendText("\n$vintage\n")
        val child = File(app, "debug").apply { mkdirs() }
        File(child, "build.gradle.kts").writeText("""
            plugins { kotlin("jvm"); id("io.github.na2te.mutakt") }
            dependencies { testImplementation("junit:junit:4.13.2") }
        """.trimIndent() + "\n$vintage\n")
        File(child, "src/main/kotlin/Ready.kt").apply {
            parentFile.mkdirs()
            writeText("fun ready(): Boolean = true")
        }
        File(child, "src/test/kotlin/ReadyTest.kt").apply {
            parentFile.mkdirs()
            writeText("class ReadyTest { @org.junit.Test fun checkReady() = org.junit.Assert.assertTrue(ready()) }")
        }

        androidGradle(dir, "9.4.1", ":mutateAggregate", "-Pmutakt=true")
        val rows = File(dir, "build/mutakt/aggregate/report.tsv").readLines().map { it.split('\t') }
        val androidIds = (0..3).map { ":app::debug#$it" }
        assertEquals((androidIds + ":app:debug#0").sorted(), rows.map { it[0] }.sorted())
        assertEquals("KILLED", rows.single { it[0] == ":app:debug#0" }[4])
        for (output in listOf(File(app, "build/mutakt/debug"), File(child, "build/mutakt"))) {
            assertTrue("compiler_scope\tverified" in File(output, "run-metadata.tsv").readLines())
        }
    }

    @Test
    fun `variant dry run publishes an empty report without executing tests`(@TempDir dir: File) {
        prepareExample(dir)
        val test = File(dir, "src/test/kotlin/example/mutakt/AgeTest.kt")
        test.writeText(test.readText().replace("assertTrue(isAdult(30))", """
            java.io.File("android-test-ran").createNewFile()
            assertTrue(isAdult(30))
        """))
        androidGradle(dir, "9.4.1", "testDebugUnitTest", "--test-dry-run", "mutateDebug", "-Pmutakt=true")
        val output = File(dir, "build/mutakt/debug")
        assertEquals("", File(output, "report.tsv").readText())
        assertTrue("dryRun" in File(output, "not-judged.txt").readText())
        assertTrue("status\tnot_judged" in File(output, "run-metadata.tsv").readLines())
        assertFalse(File(dir, "android-test-ran").exists())
    }

    @Test
    fun `mutate fails when all Android local unit tests are disabled`(@TempDir dir: File) {
        prepareExample(dir)
        File(dir, "build.gradle.kts").appendText("""

            androidComponents.beforeVariants { variant ->
                variant.hostTests.values.forEach { it.enable = false }
            }
        """.trimIndent())
        val result = androidRunner(dir, "9.4.1", "mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("mutakt: no Android local unit-test variants are enabled" in result.output, result.output)
        assertFalse(File(dir, "build/mutakt/debug/report.tsv").exists())
    }

    @Test
    fun `mutation requires Android built-in Kotlin`(@TempDir dir: File) {
        prepareExample(dir)
        val result = androidRunner(dir, "9.2.1", "mutate", "-Pmutakt=true", "-Pandroid.builtInKotlin=false").buildAndFail()
        assertTrue("mutakt Android support requires AGP 9 with built-in Kotlin enabled" in result.output, result.output)
    }

    @Test
    fun `Android consumers cannot select a JVM mutation target`(@TempDir dir: File) {
        prepareExample(dir)
        File(dir, "build.gradle.kts").appendText("\nmutakt { targetProject.set(\":core\") }\n")
        val result = androidRunner(dir, "9.4.1", "mutate", "-Pmutakt=true").buildAndFail()
        assertTrue("mutakt: targetProject is supported only in Kotlin/JVM consumer projects" in result.output, result.output)
    }

    private fun prepareExample(dir: File) {
        val sdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        assumeTrue(sdk != null && File(sdk, "platforms/android-36/android.jar").isFile, "requires Android SDK platform 36")
        val example = File(System.getProperty("mutakt.androidExample"))
        for (relative in listOf("settings.gradle.kts", "build.gradle.kts", "src")) {
            File(example, relative).copyRecursively(File(dir, relative))
        }
    }

    private fun androidGradle(dir: File, agp: String, vararg args: String) = androidRunner(dir, agp, *args).build()

    private fun androidRunner(dir: File, agp: String, vararg args: String) = GradleRunner.create().withProjectDir(dir).withArguments(
        *args, "-PmutaktVersion=${Properties().apply { AndroidMutationTest::class.java.getResourceAsStream("/mutakt.properties")!!.use(::load) }.getProperty("version")}",
        "-PmutaktRepository=${File(System.getProperty("mutakt.repo")).toURI()}",
        "-PagpVersion=$agp", "--configuration-cache", *floorArgs(RELAXED_TIMEOUT_FLOOR_MILLIS), "--stacktrace",
    ).withConsumerCoverage(dir).forwardOutput()

    private fun ordinaryReportFiles(dir: File) = listOf("build/reports/tests", "build/test-results").flatMap { relative ->
        File(dir, relative).walkTopDown().filter { it.isFile }.toList()
    }.associate { it.relativeTo(dir).path to it.readBytes() }

    private fun classFromAar(aar: File, name: String): ByteArray = ZipFile(aar).use { archive ->
        val jar = archive.getInputStream(archive.getEntry("classes.jar")).use { it.readBytes() }
        ZipInputStream(ByteArrayInputStream(jar)).use { classes ->
            var found: ByteArray? = null
            while (true) {
                val entry = classes.nextEntry ?: break
                assertFalse(entry.name.startsWith("dev/mutakt/runtime/"), "Runtime leaked into $aar")
                if (entry.name == name) found = classes.readBytes()
            }
            found ?: error("Missing $name in $aar")
        }
    }
}
