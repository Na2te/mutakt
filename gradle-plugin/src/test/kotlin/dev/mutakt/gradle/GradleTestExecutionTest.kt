package dev.mutakt.gradle

import org.gradle.api.tasks.testing.TestMetadataListener
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.gradle.testkit.runner.TaskOutcome
import java.io.File

class GradleTestExecutionTest {
    @ParameterizedTest
    @ValueSource(strings = ["property", "argument file"])
    fun `each nested run isolates the temp directory chosen by a test action`(method: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val base = File(dir, "scratch area").apply { mkdir() }
        val keep = File(base, "keep.txt").apply { writeText("existing") }
        sample.source("options.args", "\"-Djava.io.tmpdir=${base.invariantSeparatorsPath}\"")
        File(dir, "build.gradle.kts").appendText("\n" + """
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            val scratch = file("scratch area")
            tasks.test { doFirst { ${if (method == "property") "systemProperty(\"java.io.tmpdir\", scratch.absolutePath)" else "jvmArgs(\"@options.args\")"} } }
            mutakt { failureRepeats.set(1) }
        """.trimIndent())
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("src/test/java/TempTest.java", """
            import java.nio.file.*;
            public class TempTest {
                @org.junit.jupiter.api.Test void record() throws Exception {
                    Path temp = Files.createTempFile("probe", ".tmp");
                    try {
                        Path setting = Path.of(System.getProperty("java.io.tmpdir"));
                        org.junit.jupiter.api.Assertions.assertTrue(Files.isSameFile(setting, temp.getParent()));
                        Files.writeString(Path.of("seen.txt"), setting.toRealPath() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } finally { Files.delete(temp); }
                }
            }
        """)
        val observations = File(dir, "seen.txt")
        sample.gradle("test").build()
        assertEquals(base.canonicalFile, File(observations.readLines().single()).canonicalFile)
        sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        val paths = observations.readLines().drop(1).map { File(it).canonicalFile }
        assertTrue(paths.size >= 2, paths.toString())
        assertEquals(paths.size, paths.distinct().size, paths.toString())
        assertTrue(paths.all { it.parentFile == base.canonicalFile && !it.exists() }, paths.toString())
        assertEquals("existing", keep.readText())
    }

    /** 중첩 빌드의 init script는 buildSrc에도 적용됨. buildSrc에서 `:app:test`를 찾으면 기준 실행이 멈췄음. */
    @Test
    fun `Gradle execution of a subproject test works with buildSrc`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        sample.module("app")
        File(dir, "app/build.gradle.kts").appendText("\nmutakt { testExecution.set(\"gradle\") }\n")
        sample.source("buildSrc/build.gradle.kts", "plugins { java }")
        sample.source("buildSrc/src/main/java/Marker.java", "public class Marker {}")
        sample.source("app/src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("app/src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
        """)
        sample.gradle(":app:mutate", "-Pmutakt=true").build()
        val rows = File(dir, "app/build/mutakt/report.tsv").readLines().map { it.split('\t') }
        assertTrue(rows.isNotEmpty() && rows.any { it[4] == "KILLED" && "AgeTest#adult" in it.drop(6).joinToString() }, rows.toString())
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit-include", "testng-exclude"])
    fun `auto execution preserves native category and group selection`(selection: String, @TempDir dir: File) {
        val sample = nativeSelectionProject(dir, selection)
        sample.gradle("test").build()
        sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"),
            File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }

    @ParameterizedTest
    @ValueSource(strings = ["junit-include", "junit-exclude", "testng-include", "testng-exclude"])
    fun `forced direct execution diagnoses native selectors`(selection: String, @TempDir dir: File) {
        val sample = nativeSelectionProject(dir, selection)
        File(dir, "build.gradle.kts").appendText("\nmutakt { testExecution.set(\"junit\") }\n")
        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output
        val setting = if (selection.startsWith("junit")) "JUnit 4 categories" else "TestNG groups"
        assertTrue("direct JUnit execution cannot apply $setting configured on :test" in output, output)
        assertTrue("testExecution.set(\"auto\")" in output, output)
    }

    private fun nativeSelectionProject(dir: File, selection: String): SampleProject {
        val sample = SampleProject(dir, published = true)
        val junit = selection.startsWith("junit")
        val include = selection.endsWith("include")
        val dependency = if (junit) "junit:junit:4.13.2" else "org.testng:testng:7.11.0"
        val selector = if (junit) {
            if (include) "useJUnit { includeCategories(\"Selected\") }" else "useJUnit { excludeCategories(\"Excluded\") }"
        } else {
            if (include) "useTestNG { includeGroups(\"selected\") }" else "useTestNG { excludeGroups(\"excluded\") }"
        }
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("testImplementation(\"org.junit.jupiter:junit-jupiter\")",
            "testImplementation(\"$dependency\")") + "\ntasks.test { $selector }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", if (junit) """
            import org.junit.Test
            import org.junit.Assert.assertTrue
            import org.junit.experimental.categories.Category
            interface Selected
            interface Excluded
            class AgeTest {
                @Test @Category(Selected::class) fun adult() = assertTrue(isAdult(30))
                @Test @Category(Excluded::class) fun filteredOut() { error("excluded category must not run") }
            }
        """ else """
            import org.testng.annotations.Test
            import org.testng.Assert.assertTrue
            class AgeTest {
                @Test(groups = ["selected"]) fun adult() = assertTrue(isAdult(30))
                @Test(groups = ["excluded"]) fun filteredOut() { error("excluded group must not run") }
            }
        """)
        return sample
    }

    @Test
    fun `auto execution preserves method filters with configuration cache`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""
            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            tasks.test { filter { excludeTestsMatching("AgeTest.filteredOut") } }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun filteredOut() { error("excluded by the original method filter") }
            }
        """)
        sample.gradle("test").build()
        val ordinaryReport = File(dir, "build/test-results/test/TEST-AgeTest.xml")
        val original = ordinaryReport.readText()
        val first = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("score 50%" in first.output, first.output)
        val settings = metadata(dir)
        assertEquals("auto", settings["requested_execution_mode"])
        assertEquals("gradle", settings["execution_mode"])
        assertEquals("1", settings["configured_test_filter_patterns"])
        assertEquals("0", settings["ignored_test_filter_patterns"])
        val report = File(dir, "build/mutakt/report.tsv")
        val verdicts = report.readLines().map { it.split('\t')[4] }
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), verdicts)
        report.delete()
        val rerun = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertTrue("Configuration cache entry reused" in rerun.output, rerun.output)
        assertEquals(verdicts, report.readLines().map { it.split('\t')[4] })
        assertEquals(original, ordinaryReport.readText())
    }

    @Test
    fun `tests selected with --tests on the command line are the tests mutate runs`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\ndependencies { testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\") }\n")
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/WeakTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class WeakTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
        """)
        sample.source("src/test/kotlin/StrongTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class StrongTest {
                @Test fun boundary() = assertTrue(isAdult(18))
            }
        """)
        val report = File(dir, "build/mutakt/report.tsv")
        fun verdicts() = report.readLines().map { it.split('\t')[4] }

        // `test`만 WeakTest를 돌림. mutate도 같은 테스트만 돌려야 함. StrongTest까지 돌리면 점수가 부풀어 오름.
        val selected = sample.gradle("test", "--tests", "WeakTest", "mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), verdicts(), selected.output)
        assertTrue("because of its filter" in selected.output, selected.output)

        // 선택이 없어지면 다시 판정함.
        val all = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()
        assertEquals(TaskOutcome.SUCCESS, all.task(":mutate")?.outcome, all.output)
        assertEquals(listOf("KILLED", "KILLED", "SURVIVED", "KILLED"), verdicts(), all.output)
    }

    @ParameterizedTest
    @ValueSource(strings = ["8.3", "current"])
    fun `auto execution keeps native JUnit 4 and method filters without a Platform engine`(version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk17 = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk17 != null, "needs JDK 17 for Gradle 8.3")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        }
        val build = File(dir, "build.gradle.kts")
        build.writeText(build.readText().replace("testImplementation(\"org.junit.jupiter:junit-jupiter\")",
            "testImplementation(\"junit:junit:4.13.2\")") + """

            tasks.test { useJUnit(); filter { includeTestsMatching("AgeTest.adult") } }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.Test
            import org.junit.Assert.assertTrue
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
                @Test fun filteredOut() { error("excluded by the original method filter") }
            }
        """)
        sample.gradle("mutate", "-Pmutakt=true").apply { if (version != "current") withGradleVersion(version) }.build()
        val report = File(dir, "build/mutakt/report.tsv").readLines()
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), report.map { it.split('\t')[4] })
        assertTrue("AgeTest#adult" in report[0], report[0])
    }

    @Test
    fun `task hooks and forkEvery run for the baseline and each mutant with the normal heap`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        val shell = System.getenv() + ("MUTAKT_TEST_CONFIGURATION" to "shell")
        File(dir, "build.gradle.kts").appendText("""
            check(providers.environmentVariable("MUTAKT_TEST_CONFIGURATION").get() == "shell")
            val prepare = tasks.register("prepareTest") { doLast { file("prepare-runs.txt").appendText("done\n") } }
            val finish = tasks.register("finishTest") { doLast { file("finish-runs.txt").appendText("done\n") } }
            tasks.test {
                forkEvery = 1
                dependsOn(prepare)
                finalizedBy(finish)
                environment("MUTAKT_TEST_CONFIGURATION", "test")
                doFirst { systemProperty("from.hook", "ready") }
                doLast { file("hook-runs.txt").appendText("done\n") }
            }
        """)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/FirstTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Assertions.assertTrue
            import java.lang.management.ManagementFactory
            object SharedState { var count = 0 }
            class FirstTest {
                @Test fun adult() {
                    assertEquals("ready", System.getProperty("from.hook"))
                    assertEquals("test", System.getenv("MUTAKT_TEST_CONFIGURATION"))
                    assertEquals(1, ++SharedState.count)
                    assertTrue(ManagementFactory.getRuntimeMXBean().inputArguments.contains("-Xmx512m"))
                    assertTrue(isAdult(30))
                }
            }
            class SecondTest {
                @Test fun isolation() { assertEquals(1, ++SharedState.count) }
            }
        """)
        val output = try {
            sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build().output
        } catch (failure: Exception) {
            throw AssertionError(File(dir, "build/tmp/mutate/baseline.log").takeIf { it.isFile }?.readText(), failure)
        }
        assertTrue("score 50%" in output, output)
        assertEquals(13, File(dir, "hook-runs.txt").readLines().size)
        assertEquals(13, File(dir, "prepare-runs.txt").readLines().size)
        assertEquals(13, File(dir, "finish-runs.txt").readLines().size)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        val same = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build()
        assertTrue("Configuration cache entry reused" in same.output, same.output)
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":mutate")?.outcome)
        assertEquals(13, File(dir, "hook-runs.txt").readLines().size)
        File(dir, "build/mutakt/report.tsv").delete()
        val rerun = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").withEnvironment(shell).build()
        assertTrue("Configuration cache entry reused" in rerun.output, rerun.output)
        assertEquals(26, File(dir, "hook-runs.txt").readLines().size)
        assertEquals(26, File(dir, "prepare-runs.txt").readLines().size)
        assertEquals(26, File(dir, "finish-runs.txt").readLines().size)
    }

    private fun metadata(dir: File) = File(dir, "build/mutakt/run-metadata.tsv").readLines().drop(1).filter { it.isNotEmpty() }
        .associate { it.substringBefore('	') to it.substringAfter('	') }

    private fun ageSources(sample: SampleProject) {
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
        """)
    }

    @Test
    fun `a finalizer of the test task runs the test task in a separate build for every run`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("""
            val finish = tasks.register("finishTest") { doLast { file("finish-runs.txt").appendText("done\n") } }
            tasks.test { finalizedBy(finish) }
        """)
        ageSources(sample)
        val output = sample.gradle("mutate", "-Pmutakt=true").build().output
        assertEquals("gradle", metadata(dir)["execution_mode"])
        assertTrue("because of its finalizedBy (:finishTest)" in output, output)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        // 1 baseline + 4 mutants + 2 failing mutants x (control + 2 repeats + control) with failureRepeats = 2.
        assertEquals(13, File(dir, "finish-runs.txt").readLines().size)
    }

    @Test
    fun `a JaCoCo report finalizer keeps direct execution`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("""
            apply(plugin = "jacoco")
            tasks.test { finalizedBy("jacocoTestReport") }
        """)
        ageSources(sample)
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals("junit", metadata(dir)["execution_mode"])
    }

    @Test
    fun `a plain test task runs directly in auto mode`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample)
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals("junit", metadata(dir)["execution_mode"])
    }

    @Test
    fun `output and metadata callbacks require Gradle until their listeners are removed`() {
        val test = ProjectBuilder.builder().build().tasks.register("test", org.gradle.api.tasks.testing.Test::class.java).get()
        val output = TestOutputListener { _, _ -> }
        val metadata = TestMetadataListener { _, _ -> }
        test.addTestOutputListener(output)
        assertTrue(testListenersRequireGradle(test))
        test.addTestMetadataListener(metadata)
        test.removeTestOutputListener(output)
        assertTrue(testListenersRequireGradle(test))
        test.removeTestMetadataListener(metadata)
        assertFalse(testListenersRequireGradle(test))
    }

    @ParameterizedTest
    @ValueSource(strings = ["8.3", "current"])
    fun `auto preserves a test listener after the ordinary task runs and respects its removal`(version: String, @TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        if (version == "8.3") {
            val jdk17 = System.getProperty("mutakt.jdk17")
            assumeTrue(jdk17 != null, "needs JDK 17 for Gradle 8.3")
            sample.source("gradle.properties", "org.gradle.java.home=${jdk17.replace('\\', '/')}")
        }
        fun gradle(vararg args: String) = sample.gradle(*args).apply { if (version != "current") withGradleVersion(version) }
        ageSources(sample)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testRuntimeOnly("org.junit.platform:junit-platform-launcher") }
            class SuiteGate(val permit: File) : TestListener {
                override fun beforeSuite(suite: TestDescriptor) {}
                override fun beforeTest(test: TestDescriptor) {}
                override fun afterTest(test: TestDescriptor, result: TestResult) {}
                override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                    if (suite.parent == null && result.successfulTestCount < 2 && !permit.delete()) {
                        throw GradleException("suite requires two passing tests")
                    }
                }
            }
            tasks.test {
                val listener = SuiteGate(file("allow-one-suite"))
                addTestListener(listener)
                if (providers.gradleProperty("removeListener").isPresent) removeTestListener(listener)
            }
        """)
        val ordinary = gradle("test").buildAndFail()
        assertTrue("suite requires two passing tests" in ordinary.output, ordinary.output)

        // The ordinary Test succeeds once and Gradle clears its registered listeners before mutate starts.
        File(dir, "allow-one-suite").createNewFile()
        val failed = gradle("test", "mutateAggregate", "-Pmutakt=true").buildAndFail()
        assertEquals(TaskOutcome.SUCCESS, failed.task(":test")?.outcome, failed.output)
        assertEquals(TaskOutcome.FAILED, failed.task(":mutate")?.outcome, failed.output)
        assertTrue("because of its test task listeners" in failed.output, failed.output)
        assertTrue("suite requires two passing tests" in failed.output, failed.output)

        val removed = gradle("mutate", "-Pmutakt=true", "-PremoveListener=true", "--configuration-cache").build()
        assertEquals("junit", metadata(dir)["execution_mode"], removed.output)
    }

    @Test
    fun `onlyIf on the test task is honored by running the test task`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { onlyIf { true } }\n")
        ageSources(sample)
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals("gradle", metadata(dir)["execution_mode"])
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"), File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }

    @Test
    fun `an onlyIf that is false on the test task leaves the mutants unjudged with that reason`(@TempDir dir: File) {
        val sample = SampleProject(dir, published = true)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { onlyIf { false } }\n")
        ageSources(sample)
        sample.gradle("mutate", "-Pmutakt=true").build()
        assertEquals(emptyList<String>(), File(dir, "build/mutakt/report.tsv").readLines().filter { it.isNotBlank() })
        assertTrue("onlyIf condition is false" in File(dir, "build/mutakt/not-judged.txt").readText())
        assertEquals("not_judged", metadata(dir)["status"])
    }

    @Test
    fun `forced direct execution warns about test task settings it does not apply`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.source("test-listener.gradle", "tasks.test { beforeTest { throw new GradleException('direct execution ran a Gradle listener') } }")
        File(dir, "build.gradle.kts").appendText("""
            apply(from = "test-listener.gradle")
            val finish = tasks.register("finishTest") { doLast { file("finish-runs.txt").appendText("done\n") } }
            tasks.test {
                maxParallelForks = 2
                doFirst { systemProperty("from.hook", "ready") }
                finalizedBy(finish)
                onlyIf { true }
            }
            mutakt { testExecution.set("junit") }
        """)
        ageSources(sample)
        val output = sample.gradle("mutate", "-Pmutakt=true").build().output
        assertTrue("direct JUnit execution does not apply" in output, output)
        for (setting in listOf("test task listeners", "doFirst/doLast actions", "finalizedBy (:finishTest)", "onlyIf", "maxParallelForks")) {
            assertTrue(setting in output, "$setting in $output")
        }
    }

    private fun gradleExecutionProject(dir: File, testScript: String, ageTest: String): SampleProject {
        val sample = SampleProject(dir, published = true)
        // 빌드 스크립트 블록 안의 `java`는 Gradle의 java 확장이라 `java.time.…`처럼 쓸 수 없음. 맨 위에 import를 둠.
        val script = File(dir, "build.gradle.kts")
        script.writeText("import java.time.Duration\nimport java.util.Properties\n" + script.readText() +
            "\nmutakt { testExecution.set(\"gradle\") }\n" + testScript)
        sample.source("src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source("src/test/kotlin/AgeTest.kt", ageTest)
        return sample
    }

    @Test
    fun `a test task timeout under Gradle execution only bounds the run without mutants`(@TempDir dir: File) {
        // 제한을 지우지 않으면 후속 실행의 timeouts.txt 줄이 null이 아님. 바쁜 PC가 제한에 걸리지 않게 넉넉히 10분으로 둠.
        val sample = gradleExecutionProject(dir, """
            tasks.test {
                timeout.set(Duration.ofMinutes(10))
                doFirst { file("timeouts.txt").appendText(systemProperties["mutakt.mutant"].toString() + "=" + timeout.orNull + "\n") }
            }
        """, """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest {
                @Test fun adult() = assertTrue(isAdult(30))
            }
        """)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"),
            File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
        // 줄은 `<켜진 변이체>=<timeout>`임. 변이체 없는 첫 실행(기준)만 설정값을 지키고, 이후 모든 줄은 변이체 줄이든
        // 변이체 없는 대조 줄이든 null임. 줄 수나 위치가 아니라 기록된 변이체 값으로 주인을 가림.
        val timeouts = File(dir, "timeouts.txt").readLines()
        val baselines = timeouts.filter { it.startsWith("=") }
        val mutantRuns = timeouts.filterNot { it.startsWith("=") }
        assertEquals("=PT10M", timeouts.first(), timeouts.toString())
        assertTrue(baselines.drop(1).all { it == "=null" }, timeouts.toString())
        assertTrue(mutantRuns.size >= 4 && mutantRuns.all { it.endsWith("=null") }, timeouts.toString())
    }

    @Test
    fun `under Gradle execution, a run without mutants stopped by the test task timeout says so`(@TempDir dir: File) {
        val sample = gradleExecutionProject(dir, """
            tasks.test {
                timeout.set(Duration.ofSeconds(5))
                doFirst { systemProperty("marker.path", file("entered.txt").absolutePath) }
            }
        """, """
            import org.junit.jupiter.api.Test
            class AgeTest {
                @Test fun hangs() {
                    java.io.File(System.getProperty("marker.path")).writeText("entered")
                    java.util.concurrent.CountDownLatch(1).await()
                }
            }
        """)

        val output = sample.gradle("mutate", "-Pmutakt=true").buildAndFail().output

        // 5초가 워커 기동 중에 지나 테스트 본문에 들어가지 못했다면 이 시험의 전제가 깨진 것임.
        assertTrue(File(dir, "entered.txt").exists(), "the test body was never entered: " + output)
        assertTrue("did not finish within 5s" in output, output)
        assertTrue("timeout of the test task" in output, output)
        // 직접 실행의 안내에는 없고 Gradle 실행의 안내에만 있는 문구임.
        assertTrue("or the machine was busy" in output, output)
        assertTrue("System.exit" !in output, output)
    }

    @Test
    fun `a Gradle lock wait in a mutant run is not a verdict and does not stop the run`(@TempDir dir: File) {
        // 별도 빌드의 설정 단계에서 :#1을 켠 첫 실행에만 LockTimeoutException을 던짐. 생성자는 (String, File)임.
        val sample = gradleExecutionProject(dir, """
            val configurationFile = System.getProperty("mutakt.test.configuration")
            if (configurationFile != null) {
                val nested = Properties().apply { File(configurationFile).inputStream().use(::load) }
                if (nested.getProperty("mutant") == ":#1" && File(rootDir, "lock-once").createNewFile()) {
                    File(rootDir, "stopped-1.txt").writeText("stopped")
                    val type = gradle.javaClass.classLoader.loadClass("org.gradle.cache.LockTimeoutException")
                    throw type.getConstructor(String::class.java, File::class.java)
                        .newInstance("Timeout waiting to lock the test cache", File(rootDir, "x.lock")) as Throwable
                }
            }
            tasks.test {
                doFirst {
                    if (systemProperties["mutakt.mutant"] == ":#1") {
                        val after = if (file("stopped-1.txt").exists()) "after-stop" else "before-stop"
                        file("test-runs-1.txt").appendText(after + "\n")
                    }
                }
            }
        """, """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test
            class AgeTest { @Test fun adult() = assertTrue(isAdult(30)) }
        """)

        sample.gradle("mutate", "-Pmutakt=true").build()

        assertTrue(File(dir, "lock-once").exists(), "the lock wait was never simulated")
        assertTrue(File(dir, "stopped-1.txt").exists(), "the first :#1 run was not stopped")
        val testRuns = File(dir, "test-runs-1.txt").readLines()
        assertTrue(testRuns.isNotEmpty() && testRuns.all { it == "after-stop" }, "the next :#1 run did not complete: " + testRuns)
        assertEquals(listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED"),
            File(dir, "build/mutakt/report.tsv").readLines().map { it.split('\t')[4] })
    }
}
