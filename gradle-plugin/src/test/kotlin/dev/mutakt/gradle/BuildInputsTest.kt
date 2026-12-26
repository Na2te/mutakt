package dev.mutakt.gradle

import dev.mutakt.jvm.javaArgumentFileTokens
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView

/**
 * 빌드 스크립트·설정·init script가 `mutate`의 입력인지 봄. 빠지면 고친 뒤에도 지난 판정이 UP-TO-DATE로 남음.
 * 입력을 모으느라 프로젝트 디렉터리 전체를 훑으면 다른 모듈의 출력이나 읽을 수 없는 디렉터리에서 멈춤.
 */
class BuildInputsTest {
    private val weak = listOf("KILLED", "SURVIVED", "SURVIVED", "KILLED")
    private val strong = listOf("KILLED", "KILLED", "SURVIVED", "KILLED")

    private fun ageSources(sample: SampleProject, root: String = "", strict: String = "false") {
        sample.source("${root}src/main/kotlin/Age.kt", "fun isAdult(age: Int) = age >= 18")
        sample.source(
            "${root}src/test/kotlin/AgeTest.kt",
            """
            import org.junit.jupiter.api.Assertions.assertTrue
            import org.junit.jupiter.api.Test

            class AgeTest {
                @Test fun adult() {
                    assertTrue(isAdult(30))
                    if ($strict) assertTrue(isAdult(18))
                }
            }
            """,
        )
    }

    private fun statuses(buildDir: File) = File(buildDir, "mutakt/report.tsv").readLines().map { it.split('\t')[4] }

    @Test
    fun onlyTheCurrentDistributionCanSupplyGradleApiResources(@TempDir dir: File) {
        val lib = File(dir, "lib").apply { mkdir() }
        val beacon = File(lib, "gradle-installation-beacon-9.0.jar").apply { createNewFile() }
        val files = listOf(beacon)
        assertEquals(emptyList<File>(), gradleApiResources(dir, "9.0", files))
        val resources = File(lib, "gradle-runtime-api-info-9.0.jar").apply { createNewFile() }
        assertEquals(listOf(resources), gradleApiResources(dir, "9.0", files))
        assertEquals(emptyList<File>(), gradleApiResources(null, "9.0", files))
        assertEquals(emptyList<File>(), gradleApiResources(dir, "9.1", files))
        assertEquals(emptyList<File>(), gradleApiResources(dir, "9.0", listOf(File(dir, beacon.name))))
    }

    @Test
    fun projectBuilderCanReadDefaultImportsFromTheIsolatedTestClasspath(@TempDir dir: File) {
        val sample = SampleProject(dir)
        File(dir, "build.gradle.kts").appendText("""

            dependencies { testImplementation(gradleApi()) }
            tasks.test { jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED") }
            mutakt { testExecution.set("junit") }
        """.trimIndent())
        sample.source("src/main/kotlin/Enabled.kt", "fun enabled() = true")
        sample.source("src/test/kotlin/EnabledTest.kt", """
            import org.gradle.testfixtures.ProjectBuilder
            import org.junit.jupiter.api.Assertions.assertEquals
            import org.junit.jupiter.api.Test
            class EnabledTest {
                @Test fun state() {
                    val project = ProjectBuilder.builder().withName("sample").build()
                    assertEquals("sample", project.name)
                    assertEquals(true, enabled())
                }
            }
        """)
        val args = arrayOf("mutate", "-Pmutakt=true", "--configuration-cache")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*args).build(), ":mutate")
        assertEquals(listOf("KILLED"), statuses(File(dir, "build")))
        assertOutcome(TaskOutcome.UP_TO_DATE, sample.gradle(*args).build(), ":mutate")
    }

    private fun assertOutcome(expected: TaskOutcome, result: BuildResult, task: String) =
        assertEquals(expected, result.task(task)?.outcome, result.output)

    @Test
    fun `moved build directories of other modules are not read, and build scripts still make mutate run again`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        sample.module("a")
        sample.module("b")
        for (module in listOf("a", "b")) {
            File(dir, "$module/build.gradle.kts").appendText("\nlayout.buildDirectory.set(layout.projectDirectory.dir(\"target\"))\n")
            ageSources(sample, "$module/")
        }
        File(dir, "a/build.gradle.kts").appendText("apply(from = \"extra.gradle\")\n")
        sample.source("a/extra.gradle", "// 1")
        sample.source("gradle/libs.versions.toml", "[versions]\nprobe = \"1\"\n")
        sample.source("buildSrc/build.gradle.kts", "plugins { java }")
        sample.source("buildSrc/src/main/java/Marker.java", "public class Marker { /* 1 */ }")
        // `:b:compileKotlin`이 같은 빌드에서 돌아 `b/target`에 씀. `:a:mutate`가 그 출력을 읽으면 Gradle이 멈춤.
        val mutate = arrayOf(":a:mutate", ":b:mutate", "-Pmutakt=true")

        sample.gradle(*mutate).build()
        assertEquals(weak, statuses(File(dir, "a/target")))
        assertOutcome(TaskOutcome.UP_TO_DATE, sample.gradle(*mutate).build(), ":a:mutate")

        val edits = listOf(
            "a/build.gradle.kts" to "\n// edited\n",
            "a/extra.gradle" to "\n// edited\n",
            "gradle/libs.versions.toml" to "\n# edited\n",
            "buildSrc/src/main/java/Marker.java" to "\n// edited\n",
            "gradle.properties" to "\n# edited\n",
        )
        for ((path, text) in edits) {
            File(dir, path).appendText(text)
            val result = sample.gradle(*mutate).build()
            assertOutcome(TaskOutcome.SUCCESS, result, ":a:mutate")
        }
    }

    @Test
    fun `an unreadable folder in the project does not stop mutate`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample)
        val volume = File(dir, "volume").apply { mkdirs() }
        File(volume, "present.gradle").writeText("// not part of the build")
        val restore = denyListing(volume)
        try {
            // root로 돌면 막을 수 없음. 그때는 이 상황을 만들 수 없어 건너뜀.
            assumeTrue(volume.listFiles() == null, "cannot make $volume unreadable")
            sample.gradle("mutate", "-Pmutakt=true").build()
        } finally {
            restore()
        }
        assertEquals(weak, statuses(File(dir, "build")))
    }

    @Test
    fun `an init script passed on the command line is an input`(@TempDir dir: File, @TempDir scripts: File) {
        // init script의 doFirst가 `test`를 바꾸므로 mutate는 실제 `test`를 중첩 빌드로 돌림.
        val sample = SampleProject(dir, published = true)
        ageSources(sample, strict = "System.getProperty(\"strict\") == \"1\"")
        val init = File(scripts, "strict.init.gradle")
        fun policy(strict: String) = init.writeText(
            "allprojects { tasks.withType(Test).configureEach { doFirst { systemProperty 'strict', '$strict' } } }\n",
        )

        policy("1")
        val first = sample.gradle("mutate", "-Pmutakt=true", "-I", init.path).build()
        assertOutcome(TaskOutcome.SUCCESS, first, ":mutate")
        assertEquals(strong, statuses(File(dir, "build")))

        // init script만 바뀜. 지난 판정을 다시 쓰면 경계값을 더는 확인하지 않는 테스트에 강한 점수가 남음.
        policy("0")
        val changed = sample.gradle("mutate", "-Pmutakt=true", "-I", init.path).build()
        assertOutcome(TaskOutcome.SUCCESS, changed, ":mutate")
        assertEquals(weak, statuses(File(dir, "build")))
    }

    @Test
    fun `swapping the contents of two scripts with the same name makes mutate run again`(@TempDir dir: File) {
        // 스크립트의 doFirst가 `test`를 바꾸므로 mutate는 실제 `test`를 중첩 빌드로 돌림.
        val sample = SampleProject(dir, published = true)
        ageSources(sample, strict = "System.getProperty(\"strict\") == \"true\"")
        File(dir, "build.gradle.kts").appendText("\napply(from = \"gradle/a/policy.gradle\")\n")
        fun policies(a: String, b: String) {
            sample.source("gradle/a/policy.gradle", "tasks.named('test') { doFirst { systemProperty 'strict', '$a' } }")
            sample.source("gradle/b/policy.gradle", "tasks.named('test') { doFirst { systemProperty 'strict', '$b' } }")
        }
        val mutate = arrayOf("mutate", "-Pmutakt=true", "--configuration-cache")

        policies(a = "false", b = "true")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(weak, statuses(File(dir, "build")))

        // 이름이 같은 두 파일의 내용만 맞바뀜. 이름만 보면 같은 입력이라 지난 약한 점수가 남음.
        policies(a = "true", b = "false")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(strong, statuses(File(dir, "build")))
    }

    @Test
    fun `a script in a subfolder of the project is an input`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample)
        File(dir, "build.gradle.kts").appendText("\napply(from = \"config/optional/defaults.gradle\")\n")
        sample.source("config/optional/defaults.gradle", "// 1")
        val mutate = arrayOf("mutate", "-Pmutakt=true")

        sample.gradle(*mutate).build()
        assertOutcome(TaskOutcome.UP_TO_DATE, sample.gradle(*mutate).build(), ":mutate")

        File(dir, "config/optional/defaults.gradle").appendText("\n// edited\n")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
    }

    @Test
    fun `the contents of a JVM argument file are an input`(@TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample, strict = "System.getProperty(\"strict\") == \"true\"")
        // `java`는 `@` 인자 파일을 테스트의 작업 디렉터리(프로젝트 디렉터리) 기준으로 읽음.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { jvmArgs(\"@jvm.args\") }\n")
        val args = File(dir, "jvm.args")
        val mutate = arrayOf("mutate", "-Pmutakt=true", "--configuration-cache")

        args.writeText("-Dstrict=true")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(strong, statuses(File(dir, "build")))

        // 인자 파일의 내용만 바뀜. 지난 판정을 다시 쓰면 경계값을 더는 확인하지 않는 테스트에 강한 점수가 남음.
        args.writeText("-Dstrict=false")
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(weak, statuses(File(dir, "build")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["script classpath", "execution-time argument file"])
    fun `nested test inputs invalidate only changed verdicts`(input: String, @TempDir dir: File, @TempDir compilerDir: File) {
        val sample = SampleProject(dir, published = true)
        sample.source("src/main/kotlin/Feature.kt", "fun feature() = true")
        sample.source("src/test/kotlin/FeatureTest.kt", """
            import org.junit.jupiter.api.Test
            import org.junit.jupiter.api.Assertions.assertTrue
            class FeatureTest {
                @Test fun featureIsEnabled() { if (java.lang.Boolean.getBoolean("strict")) assertTrue(feature()) }
            }
        """)
        File(dir, "build.gradle.kts").appendText("\napply(from = \"policy.gradle\")\nmutakt { failureRepeats.set(1) }\n")
        val usesJar = input == "script classpath"
        sample.source("policy.gradle", if (usesJar) """
            buildscript { dependencies { classpath files('policy.jar') } }
            test { doFirst { systemProperty 'strict', policy.TestPolicy.strict() } }
        """ else """test { doFirst { jvmArgs('@runtime.args') } }""")

        fun replacePolicy(strict: Boolean) {
            if (!usesJar) {
                sample.source("runtime.args", "-Dstrict=$strict")
                return
            }
            val source = File(compilerDir, "TestPolicy.java")
            source.writeText("package policy; public class TestPolicy { public static boolean strict() { return $strict; } }")
            val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
            assertEquals(0, compiler.run(null, null, null, "--release", "11", "-d", compilerDir.path, source.path))
            java.util.jar.JarOutputStream(File(dir, "policy.jar").outputStream()).use { jar ->
                jar.putNextEntry(java.util.jar.JarEntry("policy/TestPolicy.class"))
                File(compilerDir, "policy/TestPolicy.class").inputStream().use { it.copyTo(jar) }
            }
        }
        fun mutate() = sample.gradle("mutate", "-Pmutakt=true", "--configuration-cache").build()

        replacePolicy(!usesJar)
        assertOutcome(TaskOutcome.SUCCESS, mutate(), ":mutate")
        assertEquals(listOf(if (usesJar) "SURVIVED" else "KILLED"), statuses(File(dir, "build")))
        assertOutcome(TaskOutcome.UP_TO_DATE, mutate(), ":mutate")
        replacePolicy(usesJar)
        assertOutcome(TaskOutcome.SUCCESS, mutate(), ":mutate")
        assertEquals(listOf(if (usesJar) "KILLED" else "SURVIVED"), statuses(File(dir, "build")))
    }

    @Test
    fun `the gradle properties of the Gradle user home are an input`(
        @TempDir dir: File,
        // 이 사용자 홈의 데몬이 파일을 쥔 채 남아 Windows에서 지우지 못함. 테스트가 끝나도 지우지 않음.
        @TempDir(cleanup = CleanupMode.NEVER) home: File,
    ) {
        // doFirst가 `test`를 바꾸므로 mutate는 실제 `test`를 중첩 빌드로 돌림. 그 값은 구성 단계에 사용자 홈의 속성에서 옴.
        val sample = SampleProject(dir, published = true)
        ageSources(sample, strict = "System.getProperty(\"strict\") == \"true\"")
        File(dir, "build.gradle.kts").appendText(
            "\nval strict = providers.gradleProperty(\"strict\").get()\ntasks.test { doFirst { systemProperty(\"strict\", strict) } }\n",
        )
        val properties = File(home, "gradle.properties")
        fun mutate() = sample.gradle("mutate", "-Pmutakt=true").withTestKitDir(home).withEnvironment(System.getenv() + sharedDependencyCache())

        properties.writeText("strict=true\n")
        assertOutcome(TaskOutcome.SUCCESS, mutate().build(), ":mutate")
        assertEquals(strong, statuses(File(dir, "build")))

        // 사용자 홈의 속성만 바뀜. 지난 판정을 다시 쓰면 경계값을 더는 확인하지 않는 테스트에 강한 점수가 남음.
        properties.writeText("strict=false\n")
        assertOutcome(TaskOutcome.SUCCESS, mutate().build(), ":mutate")
        assertEquals(weak, statuses(File(dir, "build")))
    }

    /**
     * 테스트 클래스패스 밖의 `-javaagent` jar를 같은 자리에서 바꿈. jar는 `test`가 의존하지 않는 태스크로 만들어 `test`의 입력에도
     * 없음. `argument file`은 그 인자를 `@` 인자 파일에 주석·따옴표와 함께 작업 디렉터리 기준 상대 경로로 둠.
     */
    @ParameterizedTest
    @ValueSource(strings = ["jvmArgs", "argument file"])
    fun `replacing a -javaagent jar outside the test classpath makes mutate run again`(where: String, @TempDir dir: File) {
        val sample = SampleProject(dir)
        ageSources(sample, strict = "System.getProperty(\"strict\") == \"true\"")
        val argument = if (where == "jvmArgs") "\"-javaagent:\" + file(\"libs/agent.jar\").path" else "\"@agent.args\""
        File(dir, "build.gradle.kts").appendText(
            """

            val agent = sourceSets.create("agent")
            tasks.register<Jar>("agentJar") {
                from(agent.output)
                destinationDirectory.set(layout.projectDirectory.dir("libs"))
                archiveFileName.set("agent.jar")
                manifest { attributes("Premain-Class" to "agent.Agent") }
            }
            tasks.test { jvmArgs($argument) }
            """.trimIndent(),
        )
        File(dir, "agent.args").writeText("# 변이 판정용 에이전트\n\"-javaagent:libs/agent.jar\"\n")
        sample.source(
            "src/agent/java/agent/Agent.java",
            """
            package agent;
            public final class Agent {
                public static void premain(String options, java.lang.instrument.Instrumentation instrumentation) throws Exception {
                    try (java.io.InputStream in = Agent.class.getResourceAsStream("/strict.txt")) {
                        System.setProperty("strict", new String(in.readAllBytes(), "UTF-8").trim());
                    }
                }
            }
            """,
        )
        val mutate = arrayOf("mutate", "-Pmutakt=true")

        sample.source("src/agent/resources/strict.txt", "true")
        sample.gradle("agentJar").build()
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(strong, statuses(File(dir, "build")))

        // 경로는 그대로이고 jar의 내용만 바뀜. 지난 판정을 다시 쓰면 경계값을 더는 확인하지 않는 테스트에 강한 점수가 남음.
        sample.source("src/agent/resources/strict.txt", "false")
        sample.gradle("agentJar").build()
        assertOutcome(TaskOutcome.SUCCESS, sample.gradle(*mutate).build(), ":mutate")
        assertEquals(weak, statuses(File(dir, "build")))
    }

    @Test
    fun `JVM argument files are split into arguments like java does`() {
        val text = "# 주석\n\"-javaagent:C:\\\\a b\\\\agent.jar=x\" -Da=1 # 끝 주석\n-Db=\" c\" -javaagent:C:\\x\\y.jar\n'-Dc=\\\n    d'\n"
        assertEquals(
            listOf("-javaagent:C:\\a b\\agent.jar=x", "-Da=1", "-Db= c", "-javaagent:C:\\x\\y.jar", "-Dc=d"),
            javaArgumentFileTokens(text.toByteArray(), Charsets.UTF_8),
        )
    }

    /**
     * 기본 TestKit 디렉터리의 의존성 캐시를 읽기 전용 캐시(`GRADLE_RO_DEP_CACHE`)로 넘기는 환경 변수. 새 사용자 홈이 의존성을
     * 다시 받지 않게 함. 그 캐시가 아직 없으면 넘기지 않고 저장소에서 받음.
     */
    private fun sharedDependencyCache(): Map<String, String> {
        val caches = File(System.getProperty("java.io.tmpdir"), ".gradle-test-kit-${System.getProperty("user.name")}/caches")
        return if (File(caches, "modules-2").isDirectory) mapOf("GRADLE_RO_DEP_CACHE" to caches.path) else emptyMap()
    }

    /** [dir]의 목록을 읽지 못하게 막고 되돌리는 함수를 돌려줌. POSIX는 권한을 비우고 Windows는 소유자 거부 ACL을 앞에 넣음. */
    private fun denyListing(dir: File): () -> Unit {
        val path = dir.toPath()
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)?.let { posix ->
            val before = posix.readAttributes().permissions()
            posix.setPermissions(emptySet())
            return { posix.setPermissions(before) }
        }
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        val before = acl.acl
        val deny = AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(acl.owner)
            .setPermissions(AclEntryPermission.LIST_DIRECTORY)
            .build()
        acl.acl = listOf(deny) + before
        return { acl.acl = before }
    }
}
