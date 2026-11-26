package dev.mutakt.gradle

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
