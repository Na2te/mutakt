package dev.mutakt.gradle

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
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
 * 무작위 값을 써서 이름으로 다시 읽어, 그사이 이름이 다른 파일로 바뀌었으면 잠근 것으로 보지 않음. POSIX에서 쥐는 동안
 * 잠금 파일이 지워지는 것은 막지 못함. mutakt끼리만 지키는 잠금이라 일반 컴파일이나 다른 빌드는 막지 않음.
 */
internal class MutateFileLock private constructor(private val channel: FileChannel, private val lock: FileLock) : Closeable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        /** [file]을 잠금. 다른 프로세스나 이 JVM의 다른 곳이 쥐고 있으면 null. */
        fun acquire(file: File): MutateFileLock? {
            val path = file.toPath().toAbsolutePath().normalize()
            Files.createDirectories(path.parent)
            val channel = FileChannel.open(path, *openOptions())
            try {
                val lock = try {
                    channel.tryLock(LOCK_POSITION, 1, false)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null && holdsName(channel, path)) return MutateFileLock(channel, lock)
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
            // 채널을 닫으면 그 채널로 잡은 잠금도 풀림.
            channel.close()
            return null
        }

        /**
         * 잠그는 바이트의 위치. Windows의 잠금은 강제여서 파일 전체를 잠그면 이름으로 다시 읽어 확인할 수 없음. 그래서
         * 내용 뒤 멀리 떨어진 한 바이트만 잠금. 러너와 `mutate` 태스크가 같은 위치를 잠가야 서로 막힘.
         */
        private const val LOCK_POSITION = Long.MAX_VALUE - 1

        private fun holdsName(channel: FileChannel, path: Path): Boolean {
            val nonce = UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII)
            channel.truncate(0)
            channel.write(ByteBuffer.wrap(nonce), 0)
            channel.force(false)
            return runCatching { Files.readAllBytes(path).contentEquals(nonce) }.getOrDefault(false)
        }

        private fun openOptions(): Array<OpenOption> {
            val options = mutableListOf<OpenOption>(StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            if (System.getProperty("os.name").startsWith("Windows")) {
                runCatching { Class.forName("com.sun.nio.file.ExtendedOpenOption").getField("NOSHARE_DELETE").get(null) as OpenOption }
                    .getOrNull()?.let(options::add)
            }
            return options.toTypedArray()
        }
    }
}
