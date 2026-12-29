package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ClassFingerprintTest {
    @Test
    fun `an initially missing classpath directory is still watched for new classes`(@TempDir dir: File) {
        val classes = File(dir, "build/classes/java/main")
        val fingerprint = ClassFingerprint(listOf(classes), rootDir = dir)
        fingerprint.checkUnchanged()

        val added = File(classes, "example/Feature.class")
        added.parentFile.mkdirs()
        File(classes, "resource.txt").writeText("unrelated")
        fingerprint.checkUnchanged()
        added.writeText("new class")
        val error = assertThrows<IllegalStateException> { fingerprint.checkUnchanged() }
        assertTrue(added.path in error.message!!, error.message)
    }

    @Test
    fun `a changed or removed class file and a changed jar of the build stop judging`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { mkdirs() }
        val adult = File(classes, "AdultKt.class").apply { writeText("with mutants") }
        val senior = File(classes, "SeniorKt.class").apply { writeText("with mutants") }
        val jar = File(dir, "core/build/libs/core.jar").apply { parentFile.mkdirs() }.apply { writeText("core") }
        // 변이 없이 다시 컴파일함, 비증분 컴파일이 디렉터리를 비움, 다른 모듈을 고쳐 다시 빌드함.
        val changes = mapOf<File, () -> Unit>(
            adult to { adult.writeText("without mutants") },
            senior to { senior.delete() },
            jar to { jar.writeText("core edited") },
        )

        changes.forEach { (file, change) ->
            val fingerprint = ClassFingerprint(listOf(classes, jar), rootDir = dir)
            change()
            val error = assertThrows<IllegalStateException> { fingerprint.checkUnchanged() }
            assertTrue(file.path in error.message!!, error.message)
        }
    }

    @Test
    fun `the same bytes written again, other files and jars outside the build are ignored`(@TempDir dir: File) {
        val project = File(dir, "project")
        val classes = File(project, "build/classes").apply { mkdirs() }
        val adult = File(classes, "AdultKt.class").apply { writeText("with mutants") }
        val library = File(dir, "gradle-cache/library.jar").apply { parentFile.mkdirs() }.apply { writeText("library") }
        val fingerprint = ClassFingerprint(listOf(classes, library), rootDir = project)

        // 같은 소스를 변이를 넣어 다시 컴파일하면 내용은 같고 수정 시각만 바뀜.
        adult.writeText("with mutants")
        adult.setLastModified(adult.lastModified() + 10_000)
        File(classes, "written-by-a-test.txt").writeText("x")
        library.writeText("library 2")

        fingerprint.checkUnchanged()
    }

    @Test
    fun `a jar in the classpath copy is watched wherever the build directory is`(@TempDir dir: File) {
        val project = File(dir, "project")
        val jar = File(dir, "included/lib.jar").apply { parentFile.mkdirs() }.apply { writeText("lib") }
        val snapshot = ClasspathSnapshot.take(listOf(jar), File(dir, "elsewhere/tmp/mutate/cp"), null)
        try {
            val mapped = snapshot.map(listOf(jar))
            val fingerprint = ClassFingerprint(mapped, rootDir = project, copyRoot = snapshot.copyRoot)

            mapped.single().writeText("lib edited")

            val error = assertThrows<IllegalStateException> { fingerprint.checkUnchanged() }
            assertTrue(mapped.single().path in error.message!!, error.message)
        } finally {
            snapshot.close()
        }
    }
}
