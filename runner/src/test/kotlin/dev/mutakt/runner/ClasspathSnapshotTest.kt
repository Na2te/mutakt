package dev.mutakt.runner

import dev.mutakt.testing.FileOperations
import dev.mutakt.testing.createDirectoryLink
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.StringWriter
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** AGP가 만들고 Robolectric이 읽는 설정의 클래스패스 안 이름. */
private const val TEST_CONFIG = "com/android/tools/test_config.properties"

private fun File.realPath() = toPath().toRealPath()

class ClasspathSnapshotTest {
    @Test
    fun aFileRemovedAfterEnumerationRetriesTheWholeCopy(@TempDir dir: File) {
        val root = Files.createDirectory(dir.toPath().resolve("classes"))
        val vanished = Files.writeString(root.resolve("stale.class"), "old")
        val kept = Files.writeString(root.resolve("live.class"), "initial")
        val source = object : Path by FileOperations().path(root) {
            override fun toAbsolutePath() = this
            override fun normalize() = this
            override fun toRealPath(vararg options: LinkOption) = this
            override fun relativize(other: Path): Path {
                // The walk has already read this entry's attributes but has not opened its contents.
                if (other == vanished) {
                    Files.delete(vanished)
                    Files.writeString(kept, "replacement")
                }
                return root.relativize(other)
            }
        }
        val classes = object : File(root.toString()) {
            override fun toPath(): Path = source
        }
        val validated = mutableListOf<Int>()
        ClasspathSnapshot.take(listOf(classes), File(dir, "copies"), null, beforeValidation = validated::add).use {
            val copy = it.map(listOf(classes)).single()
            assertEquals("replacement", File(copy, "live.class").readText())
            assertFalse(File(copy, "stale.class").exists())
            assertEquals(listOf(1), validated)
        }
        assertFalse(File(dir, "copies").exists())
    }

    @Test
    fun cleanupFailureDoesNotHideTheOriginalSnapshotError(@TempDir dir: File) {
        val root = dir.toPath().resolve("copies")
        val inaccessible = FileOperations(beforeStat = { throw SecurityException("cannot inspect copy") })
        val destination = object : File(root.toString()) {
            override fun toPath(): Path = object : Path by FileOperations().path(root) {
                override fun toAbsolutePath() = this
                override fun normalize() = this
                override fun resolve(other: String) = inaccessible.path(root.resolve(other))
            }
        }
        val warnings = mutableListOf<String>()
        val failure = IOException("validation failed")
        val thrown = assertThrows(IOException::class.java) {
            ClasspathSnapshot.take(emptyList(), destination, null, warn = warnings::add) { throw failure }
        }
        assertSame(failure, thrown)
        val leftover = Files.newDirectoryStream(root).use { it.single() }
        assertTrue("could not delete $leftover" in warnings.single())
        ClasspathSnapshot.take(emptyList(), root.toFile(), null).close()
        assertFalse(Files.exists(root))
    }

    @Test
    fun `agent options without a jar path do not become snapshot inputs`() {
        val args = listOf("-javaagent:", "-javaagent:=orphan", "-javaagent:one.jar=a=b", "-javaagent:two.jar")
        assertEquals(listOf(File("one.jar"), File("two.jar")), javaAgentJars(args))
    }

    @Test
    fun `class checks combine split test roots without counting agents or directory names as tests`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply {
            file("p/A.class", "A")
            file("p/Folder.class/data", "resource")
        }
        val pointer = dir.file("pointer.jar", "git-lfs pointer")
        val tests = jar(File(dir, "tests.jar"), "p/B.class" to "B", "p/C.class" to "C")
        val tail = jar(File(dir, "tail.jar"), "p/D.class" to "D")
        val agent = jar(File(dir, "agent.jar"), "p/Agent.class" to "agent")
        val classpath = listOf(classes, pointer, tests, tail)
        ClasspathSnapshot.take(classpath, File(dir, "work/cp"), null, javaAgents = listOf(agent)).use { snapshot ->
            val unrelated = listOf("-javaagent:$tests=x")
            assertEquals(unrelated, snapshot.mapJavaAgents(unrelated))
            val present = listOf("p.C", "p.A", "p.B", "p.C")
            snapshot.requireClasses(present)
            snapshot.requireClasses(present + "p.D")
            val missing = assertThrows(SnapshotException::class.java) {
                snapshot.requireClasses(listOf("p.Folder", "p.D", "p.Agent") + present + "p.Folder")
            }
            assertTrue("[p.Folder, p.Agent] are not in" in missing.message!!, missing.message)
        }
    }
    @Test
    fun `the snapshot follows the JVM view of versioned test classes and ignores class directories`(@TempDir dir: File) {
        val version = Runtime.version().feature()
        val jar = jar(
            File(dir, "tests.jar"),
            "META-INF/versions/$version/p/Current.class" to "current",
            "META-INF/versions/${version + 1}/p/Future.class" to "future",
            "p/Folder.class/" to "",
            attributes = mapOf("Multi-Release" to "true"),
        )
        val plain = jar(File(dir, "plain.jar"), "META-INF/versions/$version/p/Plain.class" to "plain")
        val classpath = listOf(jar, plain)
        take(dir, classpath).use { snapshot ->
            val urls = snapshot.map(classpath).map { it.toURI().toURL() }.toTypedArray()
            java.net.URLClassLoader(urls, null).use { loader ->
                assertEquals("current", loader.getResourceAsStream("p/Current.class")?.bufferedReader()?.use { it.readText() })
                snapshot.requireClasses(listOf("p.Current"))
                for (name in listOf("Future", "Plain", "Folder")) {
                    val error = assertThrows(SnapshotException::class.java) { snapshot.requireClasses(listOf("p.$name")) }
                    assertTrue("p.$name" in error.message!!)
                }
            }
        }
    }

    @Test
    fun `new and removed empty resource directories trigger a fresh snapshot`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { file("Sample.class", "A") }
        val resource = File(classes, "empty")
        val destination = File(dir, "work/cp")
        for (create in listOf(true, false)) {
            val attempts = mutableListOf<Int>()
            val warnings = mutableListOf<String>()
            ClasspathSnapshot.take(listOf(classes), destination, null, warn = warnings::add) { attempt ->
                attempts += attempt
                if (attempt == 0) assertTrue(if (create) resource.mkdir() else resource.delete())
            }.use { snapshot ->
                val copy = snapshot.map(listOf(classes)).single()
                assertEquals(create, File(copy, "empty").isDirectory)
                assertEquals(listOf(0, 1), attempts)
                assertTrue(warnings.isEmpty(), warnings.toString())
                snapshot.requireClasses(listOf("Sample"))
            }
        }
        assertFalse(destination.exists())
    }

    @Test
    fun `repeated directory changes fail without keeping partial copies`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { mkdirs() }
        val destination = File(dir, "work/cp")
        val error = assertThrows(SnapshotException::class.java) {
            ClasspathSnapshot.take(listOf(classes), destination, null) { attempt ->
                assertTrue(File(classes, "new$attempt").mkdir())
            }.close()
        }
        assertTrue("new1" in error.message!!, error.message)
        assertFalse(destination.exists())
    }
    @Test
    fun `an unreadable package must not silently disappear from the classpath`(@TempDir dir: File) {
        assumeTrue(Files.getFileStore(dir.toPath()).supportsFileAttributeView(PosixFileAttributeView::class.java))
        val classes = File(dir, "classes")
        val pkg = classes.file("hidden/Test.class", "test").parentFile.realPath()
        val permissions = Files.getPosixFilePermissions(pkg)
        try {
            Files.setPosixFilePermissions(pkg, emptySet())
            assumeTrue(!Files.isReadable(pkg), "this account can still list the package")
            val error = assertThrows(SnapshotException::class.java) { take(dir, listOf(classes)).close() }
            assertTrue("$pkg changed" in error.message!!, error.message)
            assertFalse(File(dir, "work/cp").exists())
        } finally {
            Files.setPosixFilePermissions(pkg, permissions)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `device files are rejected before reading the classpath`(@TempDir dir: File) {
        val device = File("/dev/null")
        val failure = assertThrows(SnapshotException::class.java) {
            take(dir, listOf(device)).close()
        }
        assertTrue("neither a file nor a directory" in failure.message!!, failure.message)
        assertFalse(File(dir, "work/cp").exists())
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `cleanup of a locked classpath preserves the original validation error or warns on success`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { file("A.class", "original") }
        val warnings = mutableListOf<String>()
        for (valid in listOf(false, true)) {
            val snapshot = take(dir, listOf(classes))
            FileInputStream(File(snapshot.map(listOf(classes)).single(), "A.class")).use {
                if (valid) {
                    snapshot.requireClasses(listOf("A"))
                    snapshot.closeAfterRun(null, warnings::add)
                    assertTrue(warnings.single().startsWith("mutakt: could not delete the classpath copy:"))
                    assertTrue(snapshot.copyRoot.path in warnings.single())
                } else {
                    val error = assertThrows(SnapshotException::class.java) { snapshot.requireClasses(listOf("Missing")) }
                    snapshot.closeAfterRun(error, warnings::add)
                    assertTrue("Missing" in error.message!!)
                    assertTrue(error.suppressed.single() is SnapshotException)
                    assertTrue(snapshot.copyRoot.path in error.suppressed.single().message!!)
                    assertTrue(warnings.isEmpty())
                }
            }
        }
        take(dir, listOf(classes)).close()
        assertFalse(File(dir, "work/cp").exists())
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a locked copy is reported at close and reclaimed on the next run`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { file("A.class", "original") }
        val snapshot = take(dir, listOf(classes))
        FileInputStream(File(snapshot.map(listOf(classes)).single(), "A.class")).use {
            val failure = assertThrows(SnapshotException::class.java) { snapshot.close() }
            assertTrue(snapshot.copyRoot.path in failure.message!!, failure.message)
        }
        take(dir, listOf(classes)).use { it.requireClasses(listOf("A")) }
        assertFalse(File(dir, "work/cp").exists())
        assertEquals("original", File(classes, "A.class").readText())
    }

    @Test
    fun `classpath copies preserve POSIX permissions on standalone and nested files`(@TempDir dir: File) {
        assumeTrue(Files.getFileStore(dir.toPath()).supportsFileAttributeView(PosixFileAttributeView::class.java))
        val resources = File(dir, "resources")
        val nested = resources.file("bin/tool", "script")
        val archive = jar(File(dir, "tools.jar"), "config" to "value")
        val nestedPermissions = PosixFilePermissions.fromString("rwxr-x---")
        val archivePermissions = PosixFilePermissions.fromString("r-x------")
        Files.setPosixFilePermissions(nested.toPath(), nestedPermissions)
        Files.setPosixFilePermissions(archive.toPath(), archivePermissions)

        take(dir, listOf(resources, archive)).use { snapshot ->
            val (resourceCopy, archiveCopy) = snapshot.map(listOf(resources, archive))
            assertEquals(nestedPermissions, Files.getPosixFilePermissions(File(resourceCopy, "bin/tool").toPath()))
            assertEquals(archivePermissions, Files.getPosixFilePermissions(archiveCopy.toPath()))
        }
    }

    @Test
    fun `directories and jars outside the dependency store are copied in classpath order`(@TempDir dir: File) {
        val classes = File(dir, "build/classes").apply { file("a/A.class", "A") }
        val resources = File(dir, "build/resources").apply { file("app.properties", "x=1") }
        val jar = jar(File(dir, "included/build/libs/lib.jar"), "b/B.class" to "B")
        val snapshot = take(dir, listOf(classes, resources, jar))

        val mapped = snapshot.map(listOf(classes, resources, jar))
        assertEquals(3, mapped.size)
        val copyRoot = File(dir, "work/cp").realPath()
        mapped.forEach { assertTrue(it.realPath().startsWith(copyRoot), "$it is not a copy") }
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
        val invalidHash = jar(File(store, "g/m/2.1/not-a-digest/m-2.1.jar"), "m/M.class" to "M21")
        val wrongDepth = jar(File(store, "g/m/3.0/m-3.0.jar"), "m/M.class" to "M3")
        // 변환 결과처럼 같은 캐시 안에 있어도 내용 주소 저장소가 아닌 곳은 복사함.
        val transformed = jar(File(home, "caches/transforms-4/abc/transformed/t.jar"), "t/T.class" to "T")
        val cacheDir = File(home, "caches/9.8.2/kotlin-dsl/classes").apply { file("k/K.class", "K") }
        val inputs = listOf(verified, wrongHash, invalidHash, wrongDepth, transformed, cacheDir)

        val mapped = take(dir, inputs, gradleHome = home).map(inputs)

        assertEquals(verified.realPath(), mapped[0].realPath(), "a verified store artifact was copied")
        val copyRoot = File(dir, "work/cp").realPath()
        mapped.drop(1).forEach { assertTrue(it.realPath().startsWith(copyRoot), "$it was not copied") }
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
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `copying and verifying an empty marker makes progress at the exact resource limits`(@TempDir dir: File) {
        val resources = File(dir, "resources")
        resources.file("META-INF/marker", "")
        resources.file("version", "1")
        take(dir, listOf(resources), SnapshotLimits(maxFiles = 2, maxBytes = 1)).use { snapshot ->
            val copy = snapshot.map(listOf(resources)).single()
            val marker = File(copy, "META-INF/marker")
            assertTrue(marker.isFile)
            assertEquals(0L, marker.length())
            assertEquals("1", File(copy, "version").readText())
        }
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

        assertDoesNotThrow {
            take(dir, listOf(classes), SnapshotLimits(maxFiles = 3, maxBytes = 300)).use { snapshot ->
                val copy = snapshot.map(listOf(classes)).single()
                for (i in 0..2) assertEquals("x".repeat(100), File(copy, "a/A$i.class").readText())
            }
        }
    }

    @Test
    fun `standalone classpath jars count toward the file limit`(@TempDir dir: File) {
        val jars = (1..3).map { i -> jar(File(dir, "lib$i.jar"), "entry.txt" to "library $i") }
        val limit = SnapshotLimits(maxFiles = 2)
        val allowed = jars.take(2)
        take(dir, allowed, limit).use { snapshot ->
            assertEquals(allowed.map { it.name }, snapshot.map(allowed).map { it.name })
        }

        val failure = assertThrows(SnapshotException::class.java) { take(dir, jars, limit).close() }
        assertTrue("more than 2 files" in failure.message!! && "lib3.jar" in failure.message!!, failure.message)
        assertFalse(File(dir, "work/cp").exists())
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
    fun `removing a class or replacing a jar with a directory causes a fresh copy`(@TempDir dir: File) {
        val classes = File(dir, "classes")
        val obsolete = classes.file("sample/Old.class", "old")
        val library = jar(File(dir, "lib.jar"), "sample/Library.class" to "library")
        for ((entry, staleClass) in listOf(classes to "sample.Old", library to "sample.Library")) {
            val attempts = mutableListOf<Int>()
            ClasspathSnapshot.take(listOf(entry), File(dir, "work/cp"), null) { attempt ->
                attempts.add(attempt)
                if (attempt == 0) {
                    assertTrue(if (entry == library) library.delete() else obsolete.delete())
                    entry.file("sample/New.class", "new")
                }
            }.use { snapshot ->
                assertEquals(listOf(0, 1), attempts)
                snapshot.requireClasses(listOf("sample.New"))
                val missing = assertThrows(SnapshotException::class.java) {
                    snapshot.requireClasses(listOf(staleClass))
                }
                assertTrue(staleClass in missing.message!!, missing.message)
            }
        }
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
    fun `missing class diagnostics count names beyond the first five`(@TempDir dir: File) {
        val classes = File(dir, "classes").apply { file("present/Kept.class", "present") }
        val missing = (1..7).map { "missing.Test$it" }
        take(dir, listOf(classes)).use { snapshot ->
            fun diagnostic(names: List<String>): String {
                val requested = names + "present.Kept" + names.first()
                val failure = assertThrows(SnapshotException::class.java) { snapshot.requireClasses(requested) }
                return failure.message!!.substringAfter("mutakt: test classes ").substringBefore(" are not in")
            }

            val firstFive = missing.take(5)
            assertEquals(firstFive.toString(), diagnostic(firstFive))
            assertEquals("$firstFive and 2 more", diagnostic(missing))
        }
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
            assertFalse(copy.realPath().startsWith(File(dir, "work/cp/0").realPath()), "$copy is in the directory that could not be deleted")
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
            assertFalse(copy.realPath().startsWith(File(dir, "work/cp/0").realPath()), "$copy is in the directory that could not be deleted")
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
    fun `losing the copied jar before manifest inspection discards the partial snapshot`(@TempDir dir: File) {
        val library = jar(File(dir, "library.jar"), "a/A.class" to "original")
        val destination = File(dir, "work/cp")
        // Resolving the next entry happens after the jar copy and before manifest inspection.
        val next = object : File(dir, "classes") {
            private val resolved by lazy {
                val copy = destination.walkTopDown().single { it.name == library.name }
                Files.delete(copy.toPath())
                super.toPath()
            }
            override fun toPath() = resolved
        }
        val failure = assertThrows(SnapshotException::class.java) {
            ClasspathSnapshot.take(listOf(library, next), destination, null)
        }
        assertTrue("cannot open" in failure.message!! && library.name in failure.message!!, failure.message)
        assertFalse(destination.exists())
        take(dir, listOf(library)).use { it.requireClasses(listOf("a.A")) }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a locked input never publishes a partial jar or class directory`(@TempDir dir: File) {
        val classes = File(dir, "classes")
        val entry = classes.file("a/A.class", "original")
        val library = jar(File(dir, "library.jar"), "b/B.class" to "library")
        val destination = File(dir, "work/cp")
        // Windows enforces a write lock against reads through a different handle.
        RandomAccessFile(library, "rw").use { writer ->
            writer.channel.lock().use {
                val error = assertThrows(SnapshotException::class.java) { take(dir, listOf(classes, library)) }
                assertTrue(library.name in error.message!!, error.message)
                assertFalse(destination.exists())
            }
        }
        RandomAccessFile(entry, "rw").use { writer ->
            writer.channel.lock().use {
                assertThrows(IOException::class.java) { take(dir, listOf(library, classes)) }
                assertFalse(destination.exists())
            }
        }
        take(dir, listOf(classes, library)).use { it.requireClasses(listOf("a.A", "b.B")) }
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

        val args = listOf("-javaagent:$malformed=keep=options")
        ClasspathSnapshot.take(emptyList(), File(dir, "work/cp"), null, javaAgents = javaAgentJars(args)).use {
            assertEquals(args, it.mapJavaAgents(args))
        }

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
            assertEquals(stored.realPath(), snapshot.map(listOf(stored)).single().realPath())
        }
    }

    @Test
    fun `-javaagent jars are copied like classpath jars and their arguments keep the agent options`(@TempDir dir: File) {
        val home = File(dir, "gradle-home")
        val built = jar(File(dir, "agent/build/libs/agent.jar"), "agent/A.class" to "A", attributes = mapOf("Premain-Class" to "agent.A"))
        // 저장소 jar는 그 자리에서 읽어 Boot-Class-Path도 test 태스크와 같이 풀림.
        val stored = storeJar(home, "g/agent/1.0", "agent-1.0.jar", "s/S.class" to "S", attributes = mapOf("Boot-Class-Path" to "boot.jar"))
        val directory = File(dir, "agent/build/classes").apply { file("x/X.class", "X") }
        val args = listOf(
            "-Xmx64m",
            // 옵션은 첫 `=` 뒤의 전부. 경로나 `=`가 들어 있어도 그대로 둠.
            "-javaagent:$built=destfile=${File(dir, "out.exec")},mode=a=b",
            "-javaagent:$stored",
            "-javaagent:${File(dir, "missing.jar")}=x",
            "-javaagent:$directory",
            "-javaagent:",
            "-javaagent:=options",
            "-javaagent:invalid\u0000path.jar=x",
        )

        val snapshot = ClasspathSnapshot.take(emptyList(), File(dir, "work/cp"), home, javaAgents = javaAgentJars(args))
        val mapped = snapshot.mapJavaAgents(args)

        val copy = File(mapped[1].removePrefix("-javaagent:").substringBefore('='))
        assertTrue(copy.realPath().startsWith(File(dir, "work/cp").realPath()), "${mapped[1]} is not a copy")
        assertEquals("agent.jar", copy.name)
        assertTrue(copy.readBytes().contentEquals(built.readBytes()))
        assertEquals(args[1].substringAfter('='), mapped[1].substringAfter('='), "the agent options changed")
        assertEquals(stored.realPath(), File(mapped[2].removePrefix("-javaagent:")).realPath(), "a store agent was copied")
        // 다른 인자와 테스트 JVM이 띄우지 못하는 에이전트(없음·디렉터리·빈 경로)는 그대로 둠. 디렉터리를 복사하지도 않음.
        assertEquals(listOf(args[0]) + args.drop(3), listOf(mapped[0]) + mapped.drop(3))
        assertEquals(listOf("0"), File(dir, "work/cp").listFiles()!!.single().list()!!.toList())
        snapshot.close()
        assertTrue(built.isFile && File(directory, "x/X.class").isFile, "an original was changed")
    }

    @Test
    fun `blank manifest paths do not prevent copying and verified store agents stay in place`(@TempDir dir: File) {
        val home = File(dir, "gradle-home")
        val paths = mapOf("Class-Path" to "  ", "Boot-Class-Path" to "")
        val stored = storeJar(home, "g/a/1", "a.jar", "p/A.class" to "A", attributes = paths)
        val built = jar(File(dir, "local.jar"), "p/B.class" to "B", attributes = paths)
        val args = listOf("-javaagent:$stored", "-javaagent:$built=keep")
        ClasspathSnapshot.take(listOf(built), File(dir, "work/cp"), home, javaAgents = javaAgentJars(args)).use { snapshot ->
            val local = snapshot.map(listOf(built)).single()
            assertTrue(local.realPath().startsWith(snapshot.copyRoot.realPath()))
            assertEquals(listOf("-javaagent:${stored.realPath()}", "-javaagent:$local=keep"), snapshot.mapJavaAgents(args))
            snapshot.requireClasses(listOf("p.B"))
            assertThrows(SnapshotException::class.java) { snapshot.requireClasses(listOf("p.A")) }
        }
    }

    @Test
    fun `an agent that gains a relative boot path before copying must still run in place`(@TempDir dir: File) {
        val agent = jar(File(dir, "agent.jar"), "a/A.class" to "old")
        // 매니페스트 검사와 복사 사이에 다른 빌드가 jar를 바꾸는 상황을 스레드 타이밍과 무관하게 재현함.
        val input = object : File(agent.path) {
            private val rebuilt by lazy {
                jar(agent, "a/A.class" to "new", attributes = mapOf("Boot-Class-Path" to "boot.jar")).toPath()
            }
            override fun toPath() = rebuilt
        }
        val args = listOf("-javaagent:$agent=mode=a=b")
        ClasspathSnapshot.take(emptyList(), File(dir, "work/cp"), null, javaAgents = listOf(input)).use { snapshot ->
            val copy = snapshot.map(listOf(agent)).single()
            assertTrue(copy.realPath().startsWith(snapshot.copyRoot.realPath()))
            assertTrue(copy.readBytes().contentEquals(agent.readBytes()))
            assertEquals(args, snapshot.mapJavaAgents(args))
        }
    }

    @Test
    fun `an agent jar with a manifest Class-Path or Boot-Class-Path is read in place with its argument unchanged`(@TempDir dir: File) {
        // 프로젝트에 둔 APM 에이전트처럼 jar 옆의 파일을 가리키는 에이전트. 복사본에서는 그 파일을 읽지 못해 이전처럼 그 자리에서 읽음.
        val boot = jar(File(dir, "vendor/boot-agent.jar"), "a/A.class" to "A", attributes = mapOf("Premain-Class" to "a.A", "Boot-Class-Path" to "boot.jar"))
        val classPath = jar(File(dir, "vendor/cp-agent.jar"), "a/A.class" to "A", attributes = mapOf("Premain-Class" to "a.A", "Class-Path" to "dep.jar"))
        val args = listOf("-javaagent:$boot=mode=a", "-javaagent:$classPath")

        val snapshot = ClasspathSnapshot.take(emptyList(), File(dir, "work/cp"), null, javaAgents = javaAgentJars(args))

        assertEquals(args, snapshot.mapJavaAgents(args))
        assertEquals(emptyList<String>(), File(dir, "work/cp").listFiles()!!.single().list()!!.toList(), "an agent was copied")
        snapshot.close()
        // 클래스패스 jar의 Class-Path는 그대로 실행을 멈춤.
        val failure = assertThrows(SnapshotException::class.java) { take(dir, listOf(classPath)) }
        assertTrue("manifest Class-Path" in failure.message!!, failure.message)
        // Boot-Class-Path는 에이전트를 띄울 때만 읽힘. 클래스패스 jar라면 막지 않음.
        take(dir, listOf(boot)).close()
    }

    @Test
    fun `the Android test config in a copied directory points to copies of the project files it names`(@TempDir dir: File) {
        val project = File(dir, "project")
        val intermediates = File(project, "app/build/intermediates")
        val manifest = File(intermediates, "merged_manifest/AndroidManifest.xml").apply { parentFile.mkdirs(); writeText("<manifest/>") }
        val assets = File(intermediates, "assets").apply { file("a.txt", "asset"); file("x/InAssets.class", "X") }
        val apk = File(intermediates, "apk_for_local_test/apk-for-local-test.ap_").apply { parentFile.mkdirs(); writeText("apk") }
        val other = File(intermediates, "other.txt").apply { writeText("other") }
        val outside = File(dir, "sdk/res").apply { file("values/v.xml", "outside") }
        val configDir = File(intermediates, "unit_test_config_directory/out")
        val config = File(configDir, TEST_CONFIG).apply {
            parentFile.mkdirs()
            writeText(propertiesText(mapOf(
                "android_merged_manifest" to manifest.path,
                "android_merged_assets" to assets.path,
                "android_resource_apk" to apk.path,
                "android_merged_resources" to outside.path,
                "android_custom_package" to "com.example",
                "android_other_file" to other.path,
            )))
        }
        val before = config.readBytes()

        val snapshot = ClasspathSnapshot.take(listOf(configDir), File(dir, "work/cp"), null, rootDir = project)
        val copied = Properties().apply { File(snapshot.map(listOf(configDir)).single(), TEST_CONFIG).inputStream().use(::load) }

        for (key in listOf("android_merged_manifest", "android_merged_assets", "android_resource_apk")) {
            val copy = File(copied.getProperty(key))
            assertTrue(copy.realPath().startsWith(File(dir, "work/cp").realPath()), "$key is not a copy: $copy")
        }
        assertEquals("<manifest/>", File(copied.getProperty("android_merged_manifest")).readText())
        assertEquals("asset", File(copied.getProperty("android_merged_assets"), "a.txt").readText())
        assertEquals("apk", File(copied.getProperty("android_resource_apk")).readText())
        // 프로젝트 밖의 경로, 경로가 아닌 값과 모르는 키는 그대로 둠.
        assertEquals(outside.path, copied.getProperty("android_merged_resources"))
        assertEquals("com.example", copied.getProperty("android_custom_package"))
        assertEquals(other.path, copied.getProperty("android_other_file"))
        assertTrue(before.contentEquals(config.readBytes()), "the original config was changed")
        // 설정이 가리키기만 하는 디렉터리는 클래스패스가 아님.
        assertThrows(SnapshotException::class.java) { snapshot.requireClasses(listOf("x.InAssets")) }
        snapshot.close()
    }

    @Test
    fun `the Android test config in a copied jar changes in the copy only, and values it cannot copy stay`(@TempDir dir: File) {
        val project = File(dir, "project")
        val apk = File(project, "build/apk-for-local-test.ap_").apply { parentFile.mkdirs(); writeText("apk") }
        val values = mapOf(
            "android_resource_apk" to apk.path,
            "android_merged_manifest" to File(project, "build/missing/AndroidManifest.xml").path,
            "android_merged_assets" to "build/assets",
            "android_merged_resources" to "jar:file:/libs/res.jar!/res",
        )
        val jar = jar(File(dir, "libs/config.jar"), TEST_CONFIG to propertiesText(values), "c/C.class" to "C")
        val before = jar.readBytes()

        val snapshot = ClasspathSnapshot.take(listOf(jar), File(dir, "work/cp"), null, rootDir = project)
        val copied = ZipFile(snapshot.map(listOf(jar)).single()).use { zip ->
            assertEquals("C", zip.getInputStream(zip.getEntry("c/C.class")).use { it.readBytes().toString(Charsets.UTF_8) })
            Properties().apply { zip.getInputStream(zip.getEntry(TEST_CONFIG)).use(::load) }
        }

        val apkCopy = File(copied.getProperty("android_resource_apk"))
        assertTrue(apkCopy.realPath().startsWith(File(dir, "work/cp").realPath()), "the resource APK is not a copy: $apkCopy")
        assertEquals("apk", apkCopy.readText())
        // 없는 경로, 상대 경로와 URL은 그대로 둠.
        assertEquals(values - "android_resource_apk", (copied.stringPropertyNames() - "android_resource_apk").associateWith { copied.getProperty(it) })
        assertTrue(before.contentEquals(jar.readBytes()), "the original jar was changed")
        snapshot.close()
    }

    @Test
    fun `Android paths are never rewritten inside a cached artifact or an agent outside the classpath`(@TempDir dir: File) {
        val home = File(dir, "gradle-home")
        val manifest = dir.file("app/build/AndroidManifest.xml", "<manifest/>")
        val config = TEST_CONFIG to propertiesText(mapOf("android_merged_manifest" to manifest.absolutePath))
        val cached = storeJar(home, "g/test/1.0", "test.jar", config, attributes = emptyMap())
        val agent = jar(File(dir, "agent.jar"), config, attributes = mapOf("Premain-Class" to "sample.Agent"))
        val cachedBytes = cached.readBytes()
        val agentBytes = agent.readBytes()
        ClasspathSnapshot.take(
            listOf(cached), File(dir, "work/cp"), home, javaAgents = listOf(agent), rootDir = dir,
        ).use { snapshot ->
            val agentCopy = File(snapshot.mapJavaAgents(listOf("-javaagent:$agent")).single().removePrefix("-javaagent:"))
            assertEquals(cached.realPath(), snapshot.map(listOf(cached)).single().realPath())
            assertNotEquals(agent.realPath(), agentCopy.realPath())
            assertTrue(cachedBytes.contentEquals(cached.readBytes()))
            assertTrue(agentBytes.contentEquals(agentCopy.readBytes()))
        }
    }

    @Test
    fun `unreadable and unchanged Android test inputs keep their original bytes`(@TempDir dir: File) {
        val home = File(dir, "gradle-home")
        val stored = storeJar(home, "g/res/1.0", "res.jar", "r" to "data", attributes = emptyMap())
        val unmodified = File(dir, "config").apply {
            file(TEST_CONFIG, propertiesText(mapOf(
                "android_merged_manifest" to "relative/AndroidManifest.xml",
                "android_resource_apk" to stored.absolutePath,
                "android_merged_assets" to "invalid\u0000path",
            )) + "# keep this comment\n")
        }
        val malformed = jar(File(dir, "config.jar"), TEST_CONFIG to "android_merged_resources=\\u00xz")
        val pointer = dir.file("pointer.jar", "version https://git-lfs.github.com/spec/v1\n")
        val entries = listOf(unmodified, malformed, pointer)
        ClasspathSnapshot.take(entries, File(dir, "work/cp"), home, rootDir = dir).use { snapshot ->
            for ((original, copy) in entries.zip(snapshot.map(entries))) {
                assertNotEquals(original.realPath(), copy.realPath())
                fun bytes(f: File) = (if (f.isDirectory) File(f, TEST_CONFIG) else f).readBytes()
                assertTrue(bytes(original).contentEquals(bytes(copy)), original.name)
            }
        }
    }

    @Test
    fun `a project file the Android test config names through a linked build directory is copied`(@TempDir dir: File) {
        // 빌드 디렉터리만 링크로 다른 곳(RAM 디스크 등)에 둔 프로젝트. 설정의 경로는 프로젝트 안이지만 실제 경로는 밖임.
        val project = File(dir, "project")
        val elsewhere = File(dir, "ramdisk/app-build").apply { file("AndroidManifest.xml", "<manifest/>") }
        val build = File(project, "app/build").apply { parentFile.mkdirs() }
        if (!createDirectoryLink(build, elsewhere)) abort<Unit>("cannot create a directory link")
        val configDir = File(build, "intermediates/unit_test_config_directory/out")
        File(configDir, TEST_CONFIG).apply {
            parentFile.mkdirs()
            writeText(propertiesText(mapOf("android_merged_manifest" to File(build, "AndroidManifest.xml").path)))
        }

        val snapshot = ClasspathSnapshot.take(listOf(configDir), File(dir, "work/cp"), null, rootDir = project)
        val copied = Properties().apply { File(snapshot.map(listOf(configDir)).single(), TEST_CONFIG).inputStream().use(::load) }

        val manifest = File(copied.getProperty("android_merged_manifest"))
        assertTrue(manifest.realPath().startsWith(File(dir, "work/cp").realPath()), "the manifest is not a copy: $manifest")
        assertEquals("<manifest/>", manifest.readText())
        snapshot.close()
    }

    @Test
    fun `agent jars and files the Android test config names are checked for changes like the classpath`(@TempDir dir: File) {
        val project = File(dir, "project")
        val manifest = File(project, "build/AndroidManifest.xml").apply { parentFile.mkdirs(); writeText("old") }
        val configDir = File(project, "build/config")
        File(configDir, TEST_CONFIG).apply { parentFile.mkdirs(); writeText(propertiesText(mapOf("android_merged_manifest" to manifest.path))) }
        val agent = jar(File(project, "build/agent.jar"), "a/A.class" to "old")
        fun snapshot(beforeValidation: (Int) -> Unit) = ClasspathSnapshot.take(
            listOf(configDir), File(dir, "work/cp"), null, javaAgents = listOf(agent), rootDir = project, beforeValidation = beforeValidation,
        )

        val once = snapshot { attempt ->
            if (attempt == 0) {
                manifest.writeText("new")
                jar(agent, "a/A.class" to "new")
            }
        }
        val config = Properties().apply { File(once.map(listOf(configDir)).single(), TEST_CONFIG).inputStream().use(::load) }
        assertEquals("new", File(config.getProperty("android_merged_manifest")).readText())
        val agentCopy = File(once.mapJavaAgents(listOf("-javaagent:$agent")).single().removePrefix("-javaagent:"))
        assertTrue(agentCopy.readBytes().contentEquals(agent.readBytes()), "the agent was not copied again")
        once.close()

        for (changing in listOf(manifest, agent)) {
            val failure = assertThrows(SnapshotException::class.java) { snapshot { attempt -> changing.writeText("v$attempt") } }
            assertTrue("changed while mutakt was copying" in failure.message!!, "${changing.name}: ${failure.message}")
            assertFalse(File(dir, "work/cp").exists())
        }
    }

    private fun take(dir: File, classpath: List<File>, limits: SnapshotLimits = SnapshotLimits(), gradleHome: File? = null) =
        ClasspathSnapshot.take(classpath, File(dir, "work/cp"), gradleHome, limits)

    /** [home]의 의존성 저장소 자리(`<group>/<module>/<version>/<SHA-1>/<name>`)에 내용과 이름이 맞는 jar를 만듦. */
    private fun storeJar(home: File, module: String, name: String, vararg entries: Pair<String, String>, attributes: Map<String, String>): File {
        val placeholder = jar(File(home, "caches/modules-2/files-2.1/$module/PLACEHOLDER/$name"), *entries, attributes = attributes)
        val stored = File(placeholder.parentFile.parentFile, sha1(placeholder))
        assertTrue(placeholder.parentFile.renameTo(stored))
        return File(stored, name)
    }

    /** AGP처럼 `Properties.store`로 쓴 설정. Windows 경로의 역슬래시도 이스케이프됨. */
    private fun propertiesText(values: Map<String, String>) =
        StringWriter().also { writer -> Properties().apply { putAll(values) }.store(writer, null) }.toString()

    private fun File.file(path: String, text: String) = File(this, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun jar(
        file: File,
        vararg entries: Pair<String, String>,
        classPath: String? = null,
        attributes: Map<String, String> = listOfNotNull(classPath?.let { "Class-Path" to it }).toMap(),
        manifest: Boolean = attributes.isNotEmpty(),
    ): File {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip ->
            if (manifest) {
                zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                val lines = attributes.entries.joinToString("") { (name, value) -> "$name: $value\r\n" }
                zip.write("Manifest-Version: 1.0\r\n$lines\r\n".toByteArray())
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
