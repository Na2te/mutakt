package dev.mutakt.runner

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ClasspathSnapshotTest {
    @Test
    fun `directories and jars outside the dependency store are copied in classpath order`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        val resources = File(dir, "build/resources").apply { file("app.properties", "x=1") }
        val jar = jar(File(dir, "included/build/libs/lib.jar"), "b/B.class" to "B")
        val snapshot = take(dir, listOf(classes, resources, jar))

        val mapped = snapshot.map(listOf(classes, resources, jar))
        assertEquals(3, mapped.size)
        mapped.forEach { assertTrue(it.startsWith(File(dir, "work/cp")), "$it is not a copy") }
        assertEquals("A", File(mapped[0], "a/A.class").readText())
        assertEquals("x=1", File(mapped[1], "app.properties").readText())
        assertEquals("lib.jar", mapped[2].name)
        assertTrue(mapped[2].readBytes().contentEquals(jar.readBytes()))
        snapshot.close()
        assertFalse(File(dir, "work/cp").exists(), "the copy was not deleted")
        assertEquals("A", File(classes, "a/A.class").readText(), "the original was changed")
    }

    @Test
    fun `only verified artifacts of the Gradle dependency store are used in place`(@TempDir dir: File) {
        val home = File(dir, "gradle-home")
        val store = File(home, "caches/modules-2/files-2.1")
        val verified = jar(File(store, "g/m/1.0/PLACEHOLDER/m-1.0.jar"), "m/M.class" to "M").let { placeholder ->
            File(placeholder.parentFile.parentFile, sha1(placeholder)).also { placeholder.parentFile.renameTo(it) }
                .let { File(it, "m-1.0.jar") }
        }
        val wrongHash = jar(File(store, "g/m/2.0/${"a".repeat(40)}/m-2.0.jar"), "m/M.class" to "M2")
        val wrongDepth = jar(File(store, "g/m/3.0/m-3.0.jar"), "m/M.class" to "M3")
        // 변환 결과처럼 같은 캐시 안에 있어도 내용 주소 저장소가 아닌 곳은 복사함.
        val transformed = jar(File(home, "caches/transforms-4/abc/transformed/t.jar"), "t/T.class" to "T")
        val cacheDir = File(home, "caches/9.8.2/kotlin-dsl/classes").apply { file("k/K.class", "K") }
        val inputs = listOf(verified, wrongHash, wrongDepth, transformed, cacheDir)

        val mapped = take(dir, inputs, gradleHome = home).map(inputs)

        assertEquals(verified.canonicalFile, mapped[0].canonicalFile, "a verified store artifact was copied")
        mapped.drop(1).forEach { assertTrue(it.startsWith(File(dir, "work/cp")), "$it was not copied") }
    }

    @Test
    fun `the same entry through another path is copied once and missing entries are left out`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        val alias = File(dir, "build/./classes/../classes")
        val snapshot = take(dir, listOf(classes, File(dir, "missing"), alias))

        val mapped = snapshot.map(listOf(classes, File(dir, "missing"), alias))
        assertEquals(listOf(mapped[0], mapped[0]), mapped)
        assertEquals(listOf("0"), mapped[0].parentFile.list()!!.toList())
    }

    @Test
    fun `a link inside a classpath directory stops the copy without following it`(@TempDir dir: File) {
        val outside = File(dir, "outside").apply { file("secret.txt", "keep") }
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        if (!createDirectoryLink(File(classes, "linked"), outside)) abort<Unit>("cannot create a directory link")

        val failure = assertThrows(SnapshotException::class.java) { take(dir, listOf(classes)) }

        assertTrue("is a link inside the test classpath entry" in failure.message!!, failure.message)
        assertFalse(File(dir, "work/cp").exists(), "the partial copy was left behind")
        assertEquals("keep", File(outside, "secret.txt").readText())
    }

    @Test
    fun `the byte and file limits stop the copy as it streams and leave no partial copy`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { repeat(3) { file("a/A$it.class", "x".repeat(100)) } }

        val files = assertThrows(SnapshotException::class.java) { take(dir, listOf(classes), SnapshotLimits(maxFiles = 2)) }
        assertTrue("more than 2 files" in files.message!! && "snapshotMaxFiles" in files.message!!, files.message)
        assertFalse(File(dir, "work/cp").exists())

        val bytes = assertThrows(SnapshotException::class.java) { take(dir, listOf(classes), SnapshotLimits(maxBytes = 150)) }
        assertTrue("more than 150 bytes" in bytes.message!! && "snapshotMaxBytes" in bytes.message!!, bytes.message)
        assertFalse(File(dir, "work/cp").exists())
        assertEquals(3, File(classes, "a").list()!!.size, "the originals were changed")
    }

    @Test
    fun `a classpath entry that contains the copy destination is copied without the destination`(@TempDir dir: File) {
        // 작업 디렉터리 build/tmp/mutate를 품은 build 전체가 클래스패스에 있는 경우.
        val build = File(dir, "build").apply { file("classes/A.class", "A") }
        val snapshot = ClasspathSnapshot.take(listOf(build), File(build, "tmp/mutate/cp"), null)

        val copy = snapshot.map(listOf(build)).single()
        assertEquals("A", File(copy, "classes/A.class").readText())
        assertFalse(File(copy, "tmp/mutate/cp").exists(), "the copy recursed into itself")
        snapshot.close()
    }

    @Test
    fun `a source changed during the copy is copied again and a second change stops the run`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "old") }
        val classFile = File(classes, "a/A.class")

        val once = ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null) { attempt ->
            if (attempt == 0) classFile.writeText("new")
        }
        assertEquals("new", File(once.map(listOf(classes)).single(), "a/A.class").readText())
        once.close()

        val always = assertThrows(SnapshotException::class.java) {
            ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null) { attempt -> classFile.writeText("v$attempt") }
        }
        assertTrue("changed while mutakt was copying the test classpath" in always.message!!, always.message)
        assertFalse(File(dir, "work/cp").exists())

        val added = assertThrows(SnapshotException::class.java) {
            ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null) { attempt -> File(classes, "a/Added$attempt.class").writeText("+") }
        }
        assertTrue("changed while mutakt was copying" in added.message!!, added.message)
    }

    @Test
    fun `test classes that are not in the copy stop the run`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/ATest.class", "A") }
        val jar = jar(File(dir, "lib.jar"), "b/BTest.class" to "B")
        val snapshot = take(dir, listOf(classes, jar))

        snapshot.requireClasses(listOf("a.ATest", "b.BTest"))
        val failure = assertThrows(SnapshotException::class.java) { snapshot.requireClasses(listOf("a.ATest", "a.Gone")) }
        assertTrue("[a.Gone]" in failure.message!!, failure.message)
        snapshot.close()
    }

    @Test
    fun `a copy left by an earlier runner is replaced`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        File(dir, "work/cp/7/stale.class").apply { parentFile.mkdirs(); writeText("stale") }

        val snapshot = take(dir, listOf(classes))

        assertEquals(listOf("0"), File(dir, "work/cp").list()!!.toList())
        assertNotEquals(File(dir, "work/cp/7"), snapshot.map(listOf(classes)).single())
        snapshot.close()
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a copy an earlier run could not delete does not stop the next copy`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        // 백신이 파일을 잡고 있는 것과 같음. 열린 파일이 있는 디렉터리는 Windows에서 지워지지 않음.
        val stale = File(dir, "work/cp/0/0/a/A.class").apply { parentFile.mkdirs(); writeText("stale") }
        val warnings = mutableListOf<String>()
        val held = FileInputStream(stale)
        try {
            val snapshot = ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null, warn = warnings::add)

            val copy = snapshot.map(listOf(classes)).single()
            assertFalse(copy.startsWith(File(dir, "work/cp/0")), "$copy is in the directory that could not be deleted")
            assertEquals("A", File(copy, "a/A.class").readText())
            assertTrue(stale.exists(), "the held file was deleted")
            val path = File(dir, "work/cp/0").absolutePath
            assertEquals(1, warnings.count { path in it }, warnings.toString())
            snapshot.close()
            assertTrue(File(dir, "work/cp").exists(), "the stale copy is gone")
        } finally {
            held.close()
        }

        ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null).close()
        assertFalse(File(dir, "work/cp").exists())
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a first attempt that cannot be deleted does not stop the second attempt`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "old") }
        val classFile = File(classes, "a/A.class")
        var held: FileInputStream? = null
        try {
            val snapshot = ClasspathSnapshot.take(listOf(classes), File(dir, "work/cp"), null) { attempt ->
                if (attempt == 0) {
                    classFile.writeText("new")
                    held = FileInputStream(File(dir, "work/cp/0/0/a/A.class"))
                }
            }

            val copy = snapshot.map(listOf(classes)).single()
            assertFalse(copy.startsWith(File(dir, "work/cp/0")), "$copy is in the directory that could not be deleted")
            assertEquals("new", File(copy, "a/A.class").readText())
            held?.close()
            held = null
            snapshot.close()
        } finally {
            held?.close()
        }
    }

    @Test
    fun `the mapping is fixed when the copy is taken, whatever happens to the originals afterwards`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        val jar = jar(File(dir, "libs/lib.jar"), "b/B.class" to "B")
        val other = File(dir, "other").apply { file("a/A.class", "other") }
        val alias = File(dir, "alias")
        if (!createDirectoryLink(alias, classes)) abort<Unit>("cannot create a directory link")
        val inputs = listOf(classes, jar, alias)
        val snapshot = take(dir, inputs)
        val before = snapshot.map(inputs)

        // 원본을 지우고 링크를 다른 곳으로 돌림. 복사본을 가리키는 대응은 그대로여야 함.
        classes.resolve("a/A.class").delete()
        jar.delete()
        assertTrue(alias.delete() || Files.deleteIfExists(alias.toPath()))
        assertTrue(createDirectoryLink(alias, other))

        val after = snapshot.map(inputs)
        assertEquals(before, after)
        assertEquals("A", File(after[0], "a/A.class").readText())
        assertEquals("A", File(after[2], "a/A.class").readText(), "the retargeted link was followed")
        java.util.zip.ZipFile(after[1]).use { assertTrue(it.getEntry("b/B.class") != null) }
        assertThrows(IllegalStateException::class.java) { snapshot.map(listOf(File(dir, "never-copied"))) }
        snapshot.close()
    }

    @Test
    fun `a link retargeted while the copy is taken counts as a change`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        val other = File(dir, "other").apply { file("a/A.class", "other") }
        val alias = File(dir, "alias")
        if (!createDirectoryLink(alias, classes)) abort<Unit>("cannot create a directory link")

        val failure = assertThrows(SnapshotException::class.java) {
            ClasspathSnapshot.take(listOf(alias), File(dir, "work/cp"), null) {
                Files.deleteIfExists(alias.toPath())
                alias.delete()
                createDirectoryLink(alias, if (it == 0) other else classes)
            }
        }
        assertTrue("changed while mutakt was copying" in failure.message!!, failure.message)
    }

    @Test
    fun `a jar with a manifest Class-Path stops the copy, whatever it refers to`(@TempDir dir: File) {
        val dependency = jar(File(dir, "libs/dep.jar"), "d/D.class" to "D", "shared.txt" to "from dep")
        // 같은 리소스를 가진 다른 항목. `test`에서는 app.jar 바로 뒤에 끼는 dep.jar가 이것보다 먼저 찾힘.
        val other = jar(File(dir, "other/other.jar"), "shared.txt" to "from other")
        val cases = mapOf(
            "relative, also on the classpath" to listOf(jar(File(dir, "libs/app.jar"), "a/A.class" to "A", classPath = "dep.jar"), other, dependency),
            "relative, missing" to listOf(jar(File(dir, "libs/app2.jar"), "a/A.class" to "A", classPath = "missing.jar")),
            "absolute file URL" to listOf(jar(File(dir, "libs/app3.jar"), "a/A.class" to "A", classPath = dependency.toURI().toString()), dependency),
            "not a file URL" to listOf(jar(File(dir, "libs/app4.jar"), "a/A.class" to "A", classPath = "http://example.com/x.jar")),
        )
        for ((case, classpath) in cases) {
            val failure = assertThrows(SnapshotException::class.java, { take(dir, classpath) }, case)
            assertTrue("manifest Class-Path" in failure.message!!, "$case: ${failure.message}")
            assertFalse(File(dir, "work/cp").exists(), "$case left a partial copy")
        }
        // 매니페스트가 있어도 Class-Path가 없으면 받음.
        take(dir, listOf(jar(File(dir, "libs/plain.jar"), "a/A.class" to "A", classPath = null, manifest = true))).close()
    }

    @Test
    fun `a jar whose manifest cannot be read stops the copy, and a file that is not a zip is passed over`(@TempDir dir: File) {
        // 헤더 줄에 콜론이 없는 매니페스트. JDK가 읽다 실패해 Class-Path가 있는지 알 수 없음.
        val malformed = File(dir, "libs/bad-manifest.jar").apply {
            parentFile.mkdirs()
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\r\nthis line has no colon\r\n\r\n".toByteArray())
                zip.closeEntry()
            }
        }
        val failure = assertThrows(SnapshotException::class.java) { take(dir, listOf(malformed)) }
        assertTrue("cannot read the manifest" in failure.message!!, failure.message)
        assertFalse(File(dir, "work/cp").exists())

        // Git LFS 포인터만 남은 jar처럼 zip이 아닌 파일은 테스트 JVM도 건너뛰어 그대로 복사함.
        val pointer = File(dir, "libs/lfs.jar").apply { writeText("version https://git-lfs.github.com/spec/v1\n") }
        take(dir, listOf(pointer)).close()
    }

    @Test
    fun `a dependency store jar with a manifest Class-Path is used in place`(@TempDir dir: File) {
        // 그 자리에서 읽으므로 Class-Path도 test 태스크와 똑같이 풀림(jaxb-runtime 2.3 등).
        val home = File(dir, "gradle-home")
        val placeholder = jar(File(home, "caches/modules-2/files-2.1/g/m/1.0/PLACEHOLDER/m-1.0.jar"), "m/M.class" to "M", classPath = "other.jar")
        val stored = File(placeholder.parentFile.parentFile, sha1(placeholder)).also { placeholder.parentFile.renameTo(it) }
            .let { File(it, "m-1.0.jar") }

        take(dir, listOf(stored), gradleHome = home).use { snapshot ->
            assertEquals(listOf(stored.canonicalFile), snapshot.map(listOf(stored)).map { it.canonicalFile })
        }
    }

    private fun take(dir: File, classpath: List<File>, limits: SnapshotLimits = SnapshotLimits(), gradleHome: File? = null) =
        ClasspathSnapshot.take(classpath, File(dir, "work/cp"), gradleHome, limits)

    private fun File.file(path: String, text: String) = File(this, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun jar(
        file: File, vararg entries: Pair<String, String>, classPath: String? = null, manifest: Boolean = classPath != null,
    ): File {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            if (manifest) {
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                val attribute = classPath?.let { "Class-Path: $it\r\n" }.orEmpty()
                zip.write("Manifest-Version: 1.0\r\n$attribute\r\n".toByteArray())
                zip.closeEntry()
            }
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private fun sha1(file: File) = BigInteger(1, MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(file.toPath())))
        .toString(16).padStart(40, '0')
}
