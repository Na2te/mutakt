package dev.mutakt.runner

import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.security.MessageDigest
import java.util.Properties
import java.util.jar.JarFile
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** 테스트 클래스패스를 얼려 둘 수 없을 때. 판정 없이 러너를 멈춤. */
internal class SnapshotException(message: String) : RuntimeException(message)

/** 복사하는 동안 원본이 바뀜. [ClasspathSnapshot.take]가 한 번 다시 시도함. */
private class ChangedDuringCopy(val path: Path) : Exception(path.toString())

/** 얼려 둘 크기의 상한. 넘으면 실패함. 조용히 원본을 쓰지 않음. */
internal data class SnapshotLimits(val maxBytes: Long = 1L shl 30, val maxFiles: Long = 200_000)

/** 자바 에이전트를 주는 JVM 인자의 앞부분. 인자 전체는 `-javaagent:<jar>[=<옵션>]`. */
private const val JAVA_AGENT = "-javaagent:"

/** [arg]가 `-javaagent:<jar>[=<옵션>]`이면 jar 경로와 `=`부터의 나머지. JVM처럼 첫 `=`에서 나눔. jar 경로가 비었으면 null. */
private fun javaAgent(arg: String): Pair<String, String>? {
    if (!arg.startsWith(JAVA_AGENT)) return null
    val rest = arg.substring(JAVA_AGENT.length)
    val split = rest.indexOf('=').takeIf { it >= 0 } ?: rest.length
    return rest.substring(0, split).takeIf { it.isNotEmpty() }?.let { it to rest.substring(split) }
}

/** [jvmArgs]의 `-javaagent` jar. 상대 경로는 테스트 JVM처럼 작업 디렉터리를 기준으로 풀림. */
internal fun javaAgentJars(jvmArgs: List<String>): List<File> = jvmArgs.mapNotNull { arg -> javaAgent(arg)?.let { File(it.first) } }

/** [path]를 [ClasspathSnapshot.take]가 원본을 적는 키(절대·정규화)로 바꿈. 이 파일 시스템에서 쓸 수 없는 경로면 null. */
private fun pathKey(path: String): Path? = runCatching { File(path).toPath().toAbsolutePath().normalize() }.getOrNull()

/**
 * AGP가 테스트 클래스패스의 디렉터리에 두고 Robolectric이 리소스로 읽는 설정. 병합한 매니페스트·리소스·애셋과 리소스 APK를
 * 빌드 디렉터리의 절대 경로로 가리켜, 그대로 두면 테스트 JVM이 그 파일들을 그 자리에서 읽음.
 */
private const val ANDROID_TEST_CONFIG = "com/android/tools/test_config.properties"

/** [ANDROID_TEST_CONFIG]에서 Robolectric이 파일·디렉터리 경로로 읽는 키. `android_custom_package` 등 다른 키는 경로가 아님. */
private val ANDROID_TEST_CONFIG_PATHS =
    listOf("android_merged_manifest", "android_merged_resources", "android_merged_assets", "android_resource_apk")

/**
 * 테스트 JVM이 읽는 클래스패스를 실행 전에 한 번 복사해 둔 것. 기준 실행과 모든 변이체 실행이 같은 바이트를 읽음.
 *
 * 테스트 JVM은 클래스와 리소스를 빌드 디렉터리에서 그 자리로 읽음. 다른 빌드가 클래스를 지웠다 같은 바이트로 다시 쓰면
 * 그사이 돈 실행만 클래스를 찾지 못해 실패하고(잘못된 KILLED), 내용이 같아 [ClassFingerprint]로도 잡히지 않음. 루트 밖
 * included build의 jar나 mavenLocal 스냅숏도 실행 중에 바뀔 수 있음. 그래서 바뀔 수 있는 항목은 모두 `destination/<n>`에
 * 복사하고 테스트 JVM에는 그 복사본을 줌. `<n>`은 실행마다 새로 만드는 정수 이름의 디렉터리임.
 *
 * 보장하는 것: 기준 실행과 변이체 실행이 같은, 복사할 때 읽은 바이트를 씀. 복사하는 동안 원본이 바뀐 것을 찾으면(복사 후
 * 모든 항목을 다시 읽어 목록과 비교) 한 번 다시 복사하고, 또 바뀌면 실패함. 서로 따로 쓰인 파일들이 한 빌드에서 나온
 * 것인지는 해시로 알 수 없어, 빌드 한 번의 결과를 통째로 얻었다고는 보장하지 않음.
 *
 * - 복사하지 않는 것: Gradle의 내용 주소 저장소(`<gradleUserHome>/caches/modules-2/files-2.1/<group>/<module>/<version>/
 *   <SHA-1>/<file>`)에 있고 내용의 SHA-1이 그 디렉터리 이름과 같은 파일. 이름이 내용으로 정해져 바뀌지 않는다고 봄. 그 밖의
 *   캐시(변환 결과 등)와 모든 디렉터리는 복사함.
 * - `-javaagent` jar도 같은 규칙으로 복사함([mapJavaAgents]). 매니페스트에 `Class-Path`·`Boot-Class-Path`가 있는 에이전트
 *   jar는 복사하지 않고 인자를 그대로 둬 이전처럼 그 자리에서 읽음([copyableAgent]). 실행을 멈추지 않음.
 * - 복사한 항목에 AGP의 [ANDROID_TEST_CONFIG]가 있으면 그 설정이 가리키는 빌드 루트 안의 파일도 복사하고, 복사본 설정만
 *   그 복사본을 가리키게 고침([redirectAndroidTestConfig]).
 * - 없는 항목은 뺌. 나중에 생긴 디렉터리가 실행 중에 보이지 않음.
 * - 링크: 항목 자체가 링크면 그 실제 경로를 복사함. 디렉터리 안의 링크(심볼릭 링크·junction)는 따라가지 않고 실패함.
 * - 항목이 `destination`을 품으면(빌드 디렉터리 전체가 클래스패스에 있는 경우 등) `destination`은 빼고 복사함.
 * - 같은 실제 경로는 한 번만 복사하고 순서는 그대로 둠.
 * - `destination` 안의 기존 항목은 이전 러너의 것으로 보고 지움. 작업 디렉터리 잠금을 쥔 호출자만 [take]를 부를 것.
 * - 지우지 못한 옛 복사본(취소·강제 종료나 백신이 쥔 파일)은 경고하고 남김. 실행을 막지 않고 다음 실행이 다시 지움.
 */
internal class ClasspathSnapshot private constructor(
    /** 복사본을 두는 디렉터리(`cp`)의 실제 경로. 링크 제외와 정리에 씀. */
    private val parent: Path,
    /** 이번 실행의 복사본 디렉터리(`cp/<n>`)의 실제 경로. */
    private val root: Path,
    /** 받은 항목의 경로(절대·정규화)마다 그때 읽은 실제 경로. 그때 없던 항목은 null. */
    private val originals: Map<Path, Path?>,
    /** 실제 경로마다 그 복사본(복사하지 않은 저장소 파일은 그 자신). */
    private val mapping: Map<Path, Path>,
    private val entries: List<Entry>,
    /** `-javaagent`로 받은 jar의 실제 경로. */
    private val agents: Set<Path>,
) : AutoCloseable {
    /**
     * [original]의 각 항목을 복사본으로 바꾼 클래스패스. 순서는 그대로임. 복사할 때 정한 대응만 쓰고 지금의 파일 시스템은 보지
     * 않음. 원본이 그 뒤에 지워지거나 링크가 다른 곳을 가리켜도 복사본을 가리킴. 복사할 때 없던 항목만 빠짐.
     *
     * @throws IllegalStateException [take]에 주지 않은 항목이 있으면. 복사하지 않은 항목을 조용히 빼거나 원본으로 두지 않음.
     */
    fun map(original: List<File>): List<File> = original.mapNotNull { file ->
        val key = file.toPath().toAbsolutePath().normalize()
        check(key in originals) { "mutakt: $file was not in the classpath mutakt copied" }
        originals[key]?.let { mapping.getValue(it).toFile() }
    }

    /**
     * [jvmArgs]에서 [take]가 받은 `-javaagent:<jar>`의 jar를 그 복사본(저장소 jar는 그 실제 경로)으로 바꾼 인자. `=`부터의
     * 에이전트 옵션과 인자 순서는 그대로임. 복사하지 않은 jar(없음·디렉터리, 매니페스트에 `Class-Path`·`Boot-Class-Path`가
     * 있거나 매니페스트를 읽을 수 없음)는 인자를 그대로 둬 `test`처럼 그 자리에서 읽음. `@` 인자 파일 안의 에이전트는 보지 않음.
     */
    fun mapJavaAgents(jvmArgs: List<String>): List<String> = jvmArgs.map { arg ->
        val (jar, options) = javaAgent(arg) ?: return@map arg
        val source = pathKey(jar)?.let(originals::get)?.takeIf { it in agents } ?: return@map arg
        JAVA_AGENT + mapping.getValue(source) + options
    }

    /**
     * [classNames]가 모두 복사본에 있는지 확인함. 시작할 때 고른 테스트 클래스가 복사할 때 없었으면(다른 빌드가 지우던 중)
     * 그 클래스는 돌지 않아 판정이 틀려지므로 실패함.
     */
    fun requireClasses(classNames: List<String>) {
        val pending = classNames.associateWithTo(LinkedHashMap()) { it.replace('.', '/') + ".class" }
        for (entry in entries) {
            if (pending.isEmpty()) return
            if (!entry.onClasspath) continue
            if (entry.isDirectory) {
                pending.values.removeIf { it in entry.files }
                continue
            }
            // 테스트 JVM과 같은 버전의 멀티 릴리스 jar를 한 번만 열고 남은 이름을 모두 확인함.
            // Foo.class/ 디렉터리는 클래스가 아님.
            try {
                JarFile(entry.copy.toFile(), false, ZipFile.OPEN_READ, JarFile.runtimeVersion()).use { jar ->
                    pending.values.removeIf { jar.getJarEntry(it)?.isDirectory == false }
                }
            } catch (_: IOException) {
                // 열 수 없는 jar는 테스트 JVM처럼 건너뛰고 다음 항목을 확인함.
            }
        }
        val missing = pending.keys
        if (missing.isNotEmpty()) throw SnapshotException(
            "mutakt: test classes ${missing.take(5)}${if (missing.size > 5) " and ${missing.size - 5} more" else ""} " +
                "are not in the test classpath mutakt copied; another build may have deleted them while mutate started. " +
                "Run mutate again when no other build of this project is running.",
        )
    }

    /** 이번 실행의 복사본 디렉터리. 이 아래의 클래스패스 항목이 복사본임. */
    internal val copyRoot: File get() = root.toFile()

    /**
     * 복사본을 지움. 원본은 건드리지 않음. 1초 안에 못 지우면 [SnapshotException]을 던지고 다음 실행이 지움.
     * 취소나 강제 종료 경로에서는 부르지 않음. 그 사이 도는 테스트 JVM이 지워진 복사본을 읽어 잘못된 KILLED를 남길 수 있음.
     */
    override fun close() {
        if (!RunTempDirectories.deleteUntil(root, RunTempDirectories.deadlineAfterOneSecond())) {
            throw SnapshotException("mutakt: cannot delete the classpath copy $root; the next run deletes it")
        }
        removeIfEmpty(parent)
    }

    private class Entry(
        val source: Path,
        val copy: Path,
        val copied: Boolean,
        /** 디렉터리 안의 상대 경로(하위 디렉터리는 `/`로 끝남)마다, 단일 파일이면 빈 이름 하나에 크기와 해시. */
        val files: Map<String, Record>,
        val isDirectory: Boolean,
        /** 클래스패스 항목인지. 에이전트 jar로만 받았거나 Android 테스트 설정이 가리키기만 하는 항목은 거짓. */
        val onClasspath: Boolean,
    )

    private data class Record(val size: Long, val hash: String, val modified: FileTime?)

    companion object {
        // 빈 디렉터리도 ClassLoader.getResource로 보임. 파일과 구별하는 끝의 '/'는 경로 키에만 붙임.
        private val directory = Record(0, "", null)

        /**
         * [classpath]와 [javaAgents]를 [destination] 안의 새 디렉터리 `<n>`에 복사함. [destination]에 있던 항목은 먼저 지우고,
         * 못 지운 것은 [warn]으로 알리고 남김. 원본이 복사 중에 바뀌면 새 디렉터리에 한 번 다시 하고, 그래도 바뀌면
         * [SnapshotException]. 실패하면 반쯤 만든 복사본을 지움.
         *
         * @param javaAgents `-javaagent` jar([javaAgentJars]). 일반 파일이고 [copyableAgent]인 것만 복사함.
         * @param rootDir 빌드 루트. Android 테스트 설정이 가리키는 파일 중 경로나 실제 경로가 이 안인 것만 복사함. null이면 설정을
         *   고치지 않음.
         */
        fun take(
            classpath: List<File>,
            destination: File,
            gradleUserHome: File?,
            limits: SnapshotLimits = SnapshotLimits(),
            warn: (String) -> Unit = {},
            javaAgents: List<File> = emptyList(),
            rootDir: File? = null,
            beforeValidation: (attempt: Int) -> Unit = {},
        ): ClasspathSnapshot {
            val parent = destination.toPath().toAbsolutePath().normalize()
            val store = gradleUserHome?.let { realPath(it.toPath().resolve("caches/modules-2/files-2.1")) }
            // 빌드 디렉터리가 링크로 다른 곳(RAM 디스크 등)에 있거나 루트를 링크로 열어도 설정의 경로를 루트 안으로 봄.
            val buildRoots = rootDir?.toPath()?.let { setOfNotNull(it.toAbsolutePath().normalize(), realPath(it)) }.orEmpty()
            var changed: Path? = null
            repeat(2) { attempt ->
                val target = freshDirectory(parent, warn)
                try {
                    val snapshot = copy(classpath, javaAgents, parent.toRealPath(), target.toRealPath(), store, buildRoots, limits)
                    snapshot.checkManifestClassPaths()
                    beforeValidation(attempt)
                    snapshot.firstChange()?.let { throw ChangedDuringCopy(it) }
                    return snapshot
                } catch (e: ChangedDuringCopy) {
                    changed = e.path
                    discard(target, warn)
                } catch (e: Throwable) {
                    discard(target, warn)
                    removeIfEmpty(parent)
                    throw e
                }
            }
            removeIfEmpty(parent)
            throw SnapshotException(
                "mutakt: $changed changed while mutakt was copying the test classpath, twice. Another build may be writing it; " +
                    "run mutate again when no other build of this project is running.",
            )
        }

        /**
         * [parent]의 기존 항목을 지우고(못 지운 것은 [warn]) 아직 없는 `<n>` 디렉터리를 만듦. 못 지운 옛 복사본이 새 복사본의
         * 자리를 막지 않도록 실행마다 다른 이름을 씀.
         */
        private fun freshDirectory(parent: Path, warn: (String) -> Unit): Path {
            Files.createDirectories(parent)
            val stale = Files.newDirectoryStream(parent).use { it.toList() }
            for (child in stale) {
                if (!RunTempDirectories.deleteUntil(child, RunTempDirectories.deadlineAfterOneSecond())) {
                    warn("mutakt: could not delete $child, a classpath copy left by an earlier run; a later run deletes it")
                }
            }
            var n = 0
            while (true) {
                try {
                    return Files.createDirectory(parent.resolve(n.toString()))
                } catch (_: FileAlreadyExistsException) {
                    n++
                }
            }
        }

        /** 실패한 시도의 복사본을 지움. 못 지워도 [warn]만 하고 던지지 않음. */
        private fun discard(target: Path, warn: (String) -> Unit) {
            val deleted = try {
                RunTempDirectories.deleteUntil(target, RunTempDirectories.deadlineAfterOneSecond())
            } catch (_: Exception) {
                false
            }
            if (!deleted) warn("mutakt: could not delete $target, a classpath copy of a failed attempt; a later run deletes it")
        }

        /** [parent]가 비었으면 지움. 남은 항목이 있거나 못 지우면 그대로 둠. */
        private fun removeIfEmpty(parent: Path) {
            try {
                Files.deleteIfExists(parent)
            } catch (_: IOException) {
            }
        }

        private fun copy(
            classpath: List<File>,
            javaAgents: List<File>,
            parent: Path,
            targetReal: Path,
            store: Path?,
            buildRoots: Set<Path>,
            limits: SnapshotLimits,
        ): ClasspathSnapshot {
            val budget = Budget(limits)
            val originals = LinkedHashMap<Path, Path?>()
            val bySource = LinkedHashMap<Path, Entry>()
            // [file]을 복사한 항목. 같은 실제 경로를 이미 복사했으면 그 항목이고, 없으면 null.
            fun add(file: File, onClasspath: Boolean): Entry? {
                val source = realPath(file.toPath())
                originals[file.toPath().toAbsolutePath().normalize()] = source
                if (source == null) return null
                bySource[source]?.let { return it }
                val attributes = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val copy = targetReal.resolve(bySource.size.toString())
                val entry = when {
                    attributes.isDirectory -> copyDirectory(source, copy, parent, budget, onClasspath)
                    attributes.isRegularFile && store != null && isContentAddressed(source, store) ->
                        Entry(source, source, copied = false, mapOf("" to record(source, attributes, "SHA-1")), isDirectory = false, onClasspath)
                    attributes.isRegularFile -> copyFile(source, copy, budget, onClasspath)
                    else -> throw SnapshotException("mutakt: test classpath entry $source is neither a file nor a directory")
                }
                bySource[source] = entry
                return entry
            }
            classpath.forEach { add(it, onClasspath = true) }
            // 없거나 디렉터리인 에이전트는 테스트 JVM도 띄우지 못하고, [copyableAgent]가 아닌 에이전트는 복사본에서 다른 것을 읽음.
            // 둘 다 복사하지 않고 인자를 그대로 둠.
            val agents = javaAgents
                .filter { jar -> pathKey(jar.path)?.let { Files.isRegularFile(it) && copyableAgent(it) } == true }
                .mapNotNull { add(it, onClasspath = false) }
                // 확인한 뒤 복사하기 전에 jar가 바뀌었으면 그 복사본은 쓰지 않고 그 자리에서 읽음.
                .filter { !it.copied || copyableAgent(it.copy) }
                .mapTo(HashSet()) { it.source }
            if (buildRoots.isNotEmpty()) {
                for (entry in bySource.values.toList()) {
                    if (entry.copied && entry.onClasspath) redirectAndroidTestConfig(entry, buildRoots) { add(it, onClasspath = false) }
                }
            }
            return ClasspathSnapshot(parent, targetReal, originals, bySource.mapValues { it.value.copy }, bySource.values.toList(), agents)
        }

        /**
         * 복사한 [entry]에 [ANDROID_TEST_CONFIG]가 있으면 [ANDROID_TEST_CONFIG_PATHS]의 값 중 [buildRoots] 안을 가리키는 절대
         * 경로(경로 그대로나 실제 경로)를 [add]로 복사하고, 복사본의 설정이 그 복사본을 가리키게 고침. 원본 설정은 건드리지 않음.
         * 다른 키와 상대 경로·URL, 루트 밖이거나 없는 경로, 복사하지 않은 저장소 파일은 그대로 둠.
         *
         * Robolectric처럼 `Properties.load(InputStream)`로 읽고 `store(OutputStream)`로 써서 Robolectric이 읽는 값은 고친
         * 경로만 바뀜. 읽을 수 없는 설정(`\u` 오류)은 그대로 둬 테스트가 `test`에서처럼 실패함.
         */
        private fun redirectAndroidTestConfig(entry: Entry, buildRoots: Set<Path>, add: (File) -> Entry?) {
            val properties = Properties()
            try {
                if (entry.isDirectory) {
                    if (ANDROID_TEST_CONFIG !in entry.files) return
                    Files.newInputStream(entry.copy.resolve(ANDROID_TEST_CONFIG)).use(properties::load)
                } else {
                    val found = try {
                        ZipFile(entry.copy.toFile()).use { zip ->
                            zip.getEntry(ANDROID_TEST_CONFIG)?.let { config -> zip.getInputStream(config).use(properties::load) } != null
                        }
                    } catch (_: ZipException) {
                        false
                    }
                    if (!found) return
                }
            } catch (_: IllegalArgumentException) {
                return
            }
            var changed = false
            for (key in ANDROID_TEST_CONFIG_PATHS) {
                val value = properties.getProperty(key) ?: continue
                val path = runCatching { Path.of(value) }.getOrNull()?.takeIf { it.isAbsolute }?.normalize() ?: continue
                val real = realPath(path) ?: continue
                if (buildRoots.none { root -> path.startsWith(root) || real.startsWith(root) }) continue
                val copied = add(path.toFile())?.takeIf { it.copied } ?: continue
                properties.setProperty(key, copied.copy.toString())
                changed = true
            }
            if (!changed) return
            if (entry.isDirectory) {
                Files.newOutputStream(entry.copy.resolve(ANDROID_TEST_CONFIG)).use { properties.store(it, null) }
            } else {
                FileSystems.newFileSystem(entry.copy, null as ClassLoader?).use { zip ->
                    Files.newOutputStream(zip.getPath(ANDROID_TEST_CONFIG)).use { properties.store(it, null) }
                }
            }
        }

        /**
         * 에이전트 jar [jar]를 복사본으로 바꿔도 되는지. 매니페스트의 `Class-Path`·`Boot-Class-Path`는 jar가 있는 자리를 기준으로
         * 풀려(절대 경로면 원본을 읽음) 복사본에서는 다른 것을 읽거나 아무것도 읽지 못함. 그런 jar와 매니페스트를 읽을 수 없는 jar는
         * 거짓이라 복사하지 않고 이전처럼 그 자리에서 읽음(프로젝트에 둔 APM 에이전트 등). zip이 아닌 파일은 JVM도 에이전트로 띄우지
         * 못해 복사해도 같으므로 참.
         */
        private fun copyableAgent(jar: Path): Boolean = try {
            JarFile(jar.toFile()).use { file ->
                val attributes = file.manifest?.mainAttributes
                listOf("Class-Path", "Boot-Class-Path").all { attributes?.getValue(it).isNullOrBlank() }
            }
        } catch (_: ZipException) {
            true
        } catch (_: IOException) {
            false
        }

        /**
         * 복사한 클래스패스 jar 중 매니페스트에 `Class-Path`가 있는 것이 있으면 실패함. 복사본(테스트가 실제로 읽는 바이트)을 읽음.
         *
         * `Class-Path`는 jar가 있는 자리를 기준으로 풀리고, 가리킨 항목은 그 jar 바로 뒤에 끼어 클래스패스의 다른 항목보다 먼저
         * 찾힘. 절대 `file:` 경로는 복사본이 아닌 원본을 읽음. jar를 따로 옮기면 무엇을 읽는지와 같은 이름의 클래스·리소스 중
         * 무엇이 이기는지가 바뀔 수 있어, 그 순서와 대상을 지킨다고 보일 수 없는 동안은 받지 않음.
         *
         * 복사하지 않은 저장소 jar는 보지 않음. 그 자리에서 읽으므로 `Class-Path`도 `test` 태스크와 똑같이 풀림.
         * `jaxb-runtime` 2.3처럼 저장소 jar에 `Class-Path`가 있는 일은 흔함. 에이전트 jar로만 받은 항목과 Android 테스트 설정이
         * 가리키기만 하는 파일도 보지 않음. 그런 속성이 있는 에이전트는 복사하기 전에 [copyableAgent]로 거름.
         */
        private fun ClasspathSnapshot.checkManifestClassPaths() {
            for (entry in entries) {
                if (entry.isDirectory || !entry.copied || !entry.onClasspath) continue
                val jar = try {
                    JarFile(entry.copy.toFile())
                } catch (_: ZipException) {
                    // zip이 아닌 파일(Git LFS 포인터만 남은 jar 등)은 테스트 JVM도 클래스를 읽지 못하고 건너뜀.
                    continue
                } catch (e: IOException) {
                    throw SnapshotException("mutakt: cannot open ${entry.source} to check its manifest (${e.message}).")
                }
                // 열리는 jar의 매니페스트를 읽지 못하면 Class-Path가 없다고 볼 수 없어 실패함.
                val classPath = try {
                    jar.use { it.manifest?.mainAttributes?.getValue("Class-Path") }
                } catch (e: IOException) {
                    throw SnapshotException(
                        "mutakt: cannot read the manifest of ${entry.source} (${e.message}), so mutakt cannot tell whether it has " +
                            "a manifest Class-Path, which a classpath copy does not support. Fix or replace the jar.",
                    )
                }
                if (classPath.isNullOrBlank()) continue
                throw SnapshotException(
                    "mutakt: ${entry.source} has a manifest Class-Path (${classPath.trim().take(200)}). mutakt runs the tests " +
                        "on a copy of the test classpath and cannot keep what such references load or their search order, so " +
                        "it does not support jars with a manifest Class-Path on the test classpath. Use a jar without that " +
                        "manifest attribute.",
                )
            }
        }

        /** 복사본을 만든 뒤 모든 원본을 다시 읽어 목록과 다른 첫 경로. 같으면 null. 받은 경로가 가리키는 곳이 바뀐 것도 봄. */
        private fun ClasspathSnapshot.firstChange(): Path? = originals.entries.firstOrNull { (original, source) ->
            realPath(original) != source
        }?.key ?: entries.firstNotNullOfOrNull { entry ->
            if (entry.isDirectory) {
                val now = LinkedHashMap<String, Record>()
                val excluded = parent
                val change = walk(entry.source, excluded, onDirectory = { now["$it/"] = directory }) { relative, file, attributes ->
                    now[relative] = record(file, attributes, "SHA-256")
                }
                change ?: (entry.files.keys + now.keys).firstOrNull { now[it]?.copy(modified = null) != entry.files[it]?.copy(modified = null) }
                    ?.let { entry.source.resolve(it) }
            } else {
                val attributes = runCatching {
                    Files.readAttributes(entry.source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull()
                val before = entry.files.getValue("")
                val same = attributes != null && attributes.isRegularFile && attributes.size() == before.size && if (entry.copied) {
                    record(entry.source, attributes, "SHA-256").hash == before.hash
                } else {
                    attributes.lastModifiedTime() == before.modified
                }
                if (same) null else entry.source
            }
        }

        private fun copyDirectory(source: Path, copy: Path, excluded: Path, budget: Budget, onClasspath: Boolean): Entry {
            Files.createDirectories(copy)
            val files = LinkedHashMap<String, Record>()
            val change = walk(source, excluded, onDirectory = { relative ->
                Files.createDirectories(copy.resolve(relative))
                files["$relative/"] = directory
            }) { relative, file, attributes ->
                budget.addFile(file)
                val written = copy.resolve(relative)
                files[relative] = streamCopy(file, written, budget)
                copyPermissions(file, written)
                Files.setLastModifiedTime(written, attributes.lastModifiedTime())
            }
            if (change != null) throw ChangedDuringCopy(change)
            return Entry(source, copy, copied = true, files, isDirectory = true, onClasspath)
        }

        private fun copyFile(source: Path, copyDir: Path, budget: Budget, onClasspath: Boolean): Entry {
            Files.createDirectories(copyDir)
            // 이름을 그대로 둠. 확장자로 jar를 알아보는 도구가 있음.
            val copy = copyDir.resolve(source.fileName.toString())
            budget.addFile(source)
            val record = try {
                streamCopy(source, copy, budget).also { copyPermissions(source, copy) }
            } catch (e: IOException) {
                throw ChangedDuringCopy(source)
            }
            return Entry(source, copy, copied = true, mapOf("" to record), isDirectory = false, onClasspath)
        }

        /**
         * [root] 아래를 링크를 따라가지 않고 훑음. [excluded] 아래는 건너뜀. 링크를 만나면 [SnapshotException], 읽는 도중
         * 사라진 파일이 있으면 그 경로를 돌려줌.
         */
        private fun walk(
            root: Path,
            excluded: Path,
            onDirectory: (String) -> Unit,
            onFile: (String, Path, BasicFileAttributes) -> Unit,
        ): Path? {
            var vanished: Path? = null
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (dir.startsWith(excluded)) return FileVisitResult.SKIP_SUBTREE
                    if (dir != root && (attributes.isSymbolicLink || attributes.isOther)) throw linkInside(root, dir)
                    if (dir != root) onDirectory(relative(root, dir))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (attributes.isSymbolicLink || attributes.isOther) throw linkInside(root, file)
                    try {
                        onFile(relative(root, file), file, attributes)
                    } catch (e: IOException) {
                        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw e
                        vanished = file
                        return FileVisitResult.TERMINATE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    vanished = file
                    return FileVisitResult.TERMINATE
                }
            })
            return vanished
        }

        private fun linkInside(root: Path, link: Path) = SnapshotException(
            "mutakt: $link is a link inside the test classpath entry $root. mutakt copies the classpath before running and " +
                "does not follow links inside it; replace the link with the files, or move them out of the classpath.",
        )

        private fun relative(root: Path, path: Path) = root.relativize(path).joinToString("/")

        /** [source]를 [copy]에 읽은 그대로 쓰며 SHA-256을 셈. [budget]의 바이트 상한을 넘으면 그 자리에서 멈춤. */
        private fun streamCopy(source: Path, copy: Path, budget: Budget): Record {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(copy).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        budget.addBytes(read.toLong(), source)
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        size += read
                    }
                }
            }
            return Record(size, hex(digest.digest()), null)
        }

        /**
         * POSIX 파일 시스템이면 [source]의 권한을 [copy]에 줌. 새로 쓴 파일은 실행 비트가 없어, 리소스로 둔 스크립트나 도구를
         * 실행하는 테스트가 복사본에서 실패하지 않게 함.
         */
        private fun copyPermissions(source: Path, copy: Path) {
            val view = Files.getFileAttributeView(source, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return
            Files.setPosixFilePermissions(copy, view.readAttributes().permissions())
        }

        private fun record(file: Path, attributes: BasicFileAttributes, algorithm: String): Record {
            val digest = MessageDigest.getInstance(algorithm)
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return Record(attributes.size(), hex(digest.digest()), attributes.lastModifiedTime())
        }

        /**
         * [file]이 [store](`modules-2/files-2.1`의 실제 경로) 안의 `<group>/<module>/<version>/<SHA-1>/<file>` 자리에 있고
         * 내용의 SHA-1이 그 디렉터리 이름과 같은지. Gradle은 디렉터리 이름 앞의 0을 뺄 수 있어 수로 비교함.
         */
        private fun isContentAddressed(file: Path, store: Path): Boolean {
            if (!file.startsWith(store)) return false
            val relative = store.relativize(file)
            if (relative.nameCount != 5) return false
            val name = relative.getName(3).toString()
            if (!name.matches(Regex("[0-9a-f]{1,40}"))) return false
            val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            return BigInteger(record(file, attributes, "SHA-1").hash, 16) == BigInteger(name, 16)
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        /** 링크를 풀어 낸 실제 경로. 없으면 null. */
        private fun realPath(path: Path): Path? = runCatching { path.toAbsolutePath().toRealPath() }.getOrNull()
    }

    /** 복사한 파일 수와 바이트를 세어 [limits]를 넘으면 그 자리에서 실패함. */
    private class Budget(private val limits: SnapshotLimits) {
        private var files = 0L
        private var bytes = 0L

        fun addFile(file: Path) {
            if (++files > limits.maxFiles) throw SnapshotException(
                "mutakt: the test classpath has more than ${limits.maxFiles} files to copy (reached at $file). mutakt runs " +
                    "the tests on a copy of the classpath so another build cannot change it mid-run. Raise the limit with " +
                    "mutakt { snapshotMaxFiles.set(...) }, or take large directories off the test classpath.",
            )
        }

        fun addBytes(count: Long, file: Path) {
            bytes += count
            if (bytes > limits.maxBytes) throw SnapshotException(
                "mutakt: the test classpath has more than ${limits.maxBytes} bytes to copy (reached at $file). mutakt runs " +
                    "the tests on a copy of the classpath so another build cannot change it mid-run. Raise the limit with " +
                    "mutakt { snapshotMaxBytes.set(...) }, or take large files off the test classpath.",
            )
        }
    }
}
