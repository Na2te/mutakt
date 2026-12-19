package dev.mutakt.gradle

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/**
 * `mutate` 태스크와 그 러너가 쓰는 잠금 파일. [workDir](태스크의 임시 디렉터리)마다 하나씩이고, `clean`이 지우지 않는
 * [rootDir]의 `.gradle/mutakt/locks`에 둠.
 *
 * - [task]: `mutate` 태스크가 결과 파일을 지우거나 러너의 인자 파일을 쓰기 전부터 러너가 끝날 때까지 쥠. 직접 띄운
 *   러너(`--lock-file` 없이)도 같은 `--root-dir`·`--work-dir`이면 이것을 잡고 돌아, 태스크가 준비하는 동안 시작하지 않음.
 * - [runner]: 러너가 작업 디렉터리에 무엇이든 쓰기 전부터 끝날 때까지 쥠(러너의 `WorkDirLock`). Gradle이 사라져 [task]가
 *   풀려도 러너가 아직 살아 있으면 이 잠금이 남아, 다음 `mutate`는 아무것도 건드리지 않고 멈춤.
 */
internal class MutateLockFiles(rootDir: File, workDir: File) {
    private val key = key(workDir)
    private val dir = File(rootDir, ".gradle/mutakt/locks")
    val task = File(dir, "$key.mutate.lock")
    val runner = File(dir, "$key.runner.lock")
    val outputReceipt = File(rootDir, ".gradle/mutakt/outputs/$key.properties")

    /** 러너가 늘 잡는 작업 디렉터리 안의 잠금(러너의 `WorkDirLock.FILE_NAME`). 직접 띄운 러너도 이것은 쥠. */
    val localRunner = File(workDir, ".runner.lock")

    companion object {
        /** 잠금 파일 이름의 키. 러너의 `MutateLockPaths.key`와 같은 규칙이어야 함(두 모듈의 시험이 같은 값을 확인함). */
        fun key(workDir: File): String = keyOf(workDir.canonicalFile.path)

        /** 정규 경로 [canonicalPath]의 UTF-8 바이트를 SHA-256으로 줄인 앞 16자. */
        fun keyOf(canonicalPath: String): String = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
    }
}

/**
 * 프로세스 간 잠금. [acquire]가 돌려준 것을 닫을 때까지 쥠. 같은 JVM 안에서도 두 번 잡을 수 없음.
 *
 * OS 잠금은 이름이 아니라 열린 파일에 걸림. Windows에서는 지우기를 허용하지 않고 열어 쥐는 동안 지워지지 않음. 잠근 뒤
 * 무작위 값([token])을 써서 이름으로 다시 읽어, 그사이 이름이 다른 파일로 바뀌었으면 잠근 것으로 보지 않음. POSIX에서 쥐는
 * 동안 잠금 파일이 지워지는 것은 막지 못해, 쥔 쪽이 [stillHeld]로 확인함. mutakt끼리만 지키는 잠금이라 일반 컴파일이나
 * 다른 빌드는 막지 않음.
 *
 * POSIX의 잠금(`fcntl`)은 프로세스에 걸려, 같은 파일의 기술자를 하나라도 닫으면 그 프로세스의 잠금이 모두 풀림. 그래서 쥐는
 * 동안 이 파일의 기술자를 닫지 않음. 이름 확인에 연 기술자도 놓을 때까지 열어 두고, 이 JVM이 이미 쥔 파일은 다시 잡으려 해도
 * 새로 열지 않고 거절함.
 */
internal class MutateFileLock private constructor(
    private val path: Path,
    private val key: Any,
    /** 잠근 뒤 이 파일에 쓴 무작위 값. 파일의 내용 전부이고, 다른 프로세스가 이 파일이 아직 그 이름에 있는지 볼 때 씀. */
    val token: String,
    private val channel: FileChannel,
    private val lock: FileLock,
    private val nameCheck: FileChannel,
) : Closeable {
    /** 잠근 파일의 이름. */
    val file: File get() = path.toFile()

    /**
     * [file]이 아직 이 잠금이 쥔 파일을 가리키는지. 지워졌거나 다른 파일로 바뀌었으면 거짓이고, 그 이름에는 다른 프로세스가
     * 새 잠금을 잡을 수 있음. 이름의 파일 키만 읽고 기술자는 열지 않음. 쥐는 동안 지우지 못하게 연 파일(Windows)은 늘 참.
     */
    fun stillHeld(): Boolean = NOSHARE_DELETE != null || try {
        identity(path) == key
    } catch (_: IOException) {
        false
    }

    override fun close(): Unit = synchronized(HELD) {
        if (HELD[key] !== this) return
        HELD.remove(key)
        // 쥐는 동안에는 이 파일의 어떤 기술자도 닫지 않았음. 놓을 때 잠금을 풀고 두 기술자를 모두 닫음.
        closeAll({ lock.release() }, channel::close, nameCheck::close)
    }

    companion object {
        /**
         * 이 JVM이 쥔 잠금. 파일 키(POSIX의 장치·inode)나 실제 경로로 찾음. 이미 쥔 파일은 기술자를 열지도 않고 거절함. POSIX에서
         * 같은 파일을 새로 열었다 닫으면 쥐고 있던 잠금이 풀리기 때문임.
         */
        private val HELD = HashMap<Any, MutateFileLock>()

        /**
         * 이 JVM의 다른 코드(다른 클래스로더에 올라온 같은 클래스 등)가 이미 잠가 `OverlappingFileLockException`이 난 파일의
         * 채널. 닫으면 그 잠금이 풀릴 수 있어 닫지 않고 파일마다 하나만 둠. 다음 시도는 새로 열지 않고 이 채널로 다시 잠가 봄.
         * 그 코드가 놓은 뒤에는 잠금이 잡히고, 이 채널이 잠금을 쥐는 채널이 됨.
         */
        private val RETAINED = HashMap<Any, FileChannel>()

        /** [file]을 잠금. 다른 프로세스나 이 JVM의 다른 곳이 쥐고 있으면 null. */
        @JvmOverloads
        fun acquire(
            file: File,
            tryLock: (FileChannel, Long, Long, Boolean) -> FileLock? = FileChannel::tryLock,
        ): MutateFileLock? = synchronized(HELD) {
            val path = file.toPath().toAbsolutePath().normalize()
            Files.createDirectories(path.parent)
            val existing = if (Files.exists(path)) identity(path) else null
            if (existing != null && existing in HELD) return null
            val retained = existing?.let { RETAINED.remove(it) }
            val channel = retained ?: FileChannel.open(path, *lockOpenOptions())
            // 이 채널과 잠금을 누가 맡는지. 끝까지 아무도 맡지 않으면 finally에서 모두 닫음. 이 JVM은 이 파일의 다른 잠금을
            // 쥐고 있지 않아(위에서 확인함) 닫아도 남의 잠금이 풀리지 않음. 잡은 잠금은 우리 것이라 놓는 것이 맞음.
            var handedOver = false
            var acquired: FileLock? = null
            var nameCheck: FileChannel? = null
            try {
                acquired = try {
                    tryLock(channel, LOCK_POSITION, 1, false)
                } catch (_: OverlappingFileLockException) {
                    RETAINED[existing ?: runCatching { identity(path) }.getOrElse { path.toString() }] = channel
                    handedOver = true
                    return null
                }
                val lock = acquired ?: return null
                // 이름 확인 전에 읽음. 확인이 맞으면 이 값이 잠근 파일의 것이고, 그 뒤 이름이 바뀌면 [stillHeld]가 알아챔.
                val key = try { identity(path) } catch (_: IOException) { return null }
                val token = UUID.randomUUID().toString()
                nameCheck = openNameCheck(channel, path, token.toByteArray(Charsets.US_ASCII)) ?: return null
                return MutateFileLock(path, key, token, channel, lock, nameCheck).also {
                    HELD[key] = it
                    handedOver = true
                }
            } finally {
                if (!handedOver) {
                    if (acquired == null && retained != null) {
                        // 다시 잠가 보던 채널. 이 JVM의 다른 코드가 아직 쥐고 있을 수 있어 닫지 않고 돌려 둠.
                        RETAINED[existing] = retained
                    } else {
                        closeAll(*listOfNotNull(nameCheck).map { it::close }.toTypedArray(), channel::close)
                    }
                }
            }
        }

        /** [path]가 가리키는 파일을 가리는 값. 기술자를 열지 않음. POSIX에서는 파일 키, 없으면(Windows) 실제 경로. */
        private fun identity(path: Path): Any =
            Files.readAttributes(path, BasicFileAttributes::class.java).fileKey() ?: path.toRealPath().toString()

        /**
         * 잠그는 바이트의 위치. Windows의 잠금은 강제여서 파일 전체를 잠그면 이름으로 다시 읽어 확인할 수 없음. 그래서
         * 내용 뒤 멀리 떨어진 한 바이트만 잠금. 러너와 `mutate` 태스크가 같은 위치를 잠가야 서로 막힘.
         */
        private const val LOCK_POSITION = Long.MAX_VALUE - 1

        /**
         * 쥔 파일에 무작위 값 [nonce]를 쓰고 [path]로 새로 열어 다시 읽음. 읽은 값이 같으면 그 기술자를 돌려줌. 다르면 null이고,
         * 이름이 다른 파일을 가리키게 됐거나 다른 프로그램이 이 파일에 썼을 수 있어 잠근 것으로 보지 않음. 돌려준 기술자는 잠금을
         * 놓을 때까지 닫지 않아야 함([close]). 이 함수가 연 기술자는 이 함수가 맡아, 값이 다르거나 예외가 나면 여기서 닫음.
         */
        private fun openNameCheck(channel: FileChannel, path: Path, nonce: ByteArray): FileChannel? {
            channel.truncate(0)
            channel.write(ByteBuffer.wrap(nonce), 0)
            channel.force(false)
            val reader = try {
                FileChannel.open(path, StandardOpenOption.READ)
            } catch (_: IOException) {
                return null
            }
            var matches = false
            try {
                val read = ByteBuffer.allocate(nonce.size + 1)
                while (read.hasRemaining() && reader.read(read, read.position().toLong()) > 0) {
                    // 끝까지 읽음.
                }
                matches = read.position() == nonce.size && read.array().copyOf(nonce.size).contentEquals(nonce)
                return if (matches) reader else null
            } finally {
                // 값이 다르면 이 잠금을 포기함. 이 기술자를 닫아 우리 잠금이 풀리는 것도 포기하는 것이라 괜찮음.
                if (!matches) reader.close()
            }
        }

        /** [actions]를 모두 차례로 함. 앞의 것이 실패해도 뒤의 것을 하고, 첫 예외를 던짐. */
        private fun closeAll(vararg actions: () -> Unit) {
            var failure: Throwable? = null
            for (action in actions) {
                try {
                    action()
                } catch (e: Throwable) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                }
            }
            failure?.let { throw it }
        }

        /** Windows에서 쥐는 동안 지워지지 않게 지우기 공유를 허용하지 않는 옵션. 이 JDK에 없거나 Windows가 아니면 null. */
        private val NOSHARE_DELETE: OpenOption? = if (!System.getProperty("os.name").startsWith("Windows")) null else
            runCatching { Class.forName("com.sun.nio.file.ExtendedOpenOption").getField("NOSHARE_DELETE").get(null) as OpenOption }
                .getOrNull()

        private fun lockOpenOptions(): Array<OpenOption> = listOfNotNull<OpenOption>(
            StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE, NOSHARE_DELETE,
        ).toTypedArray()
    }
}
