package dev.mutakt.runner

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
import java.util.UUID

/**
 * 러너 작업 디렉터리의 프로세스 간 잠금. [acquire]가 돌려준 것을 닫을 때까지 쥠.
 *
 * 러너는 시작할 때 앞 러너가 남긴 실행 디렉터리(`run-*`)를 지우고 인자 파일을 다시 씀. 같은 모듈의 `mutate`가 두 빌드에서
 * 동시에 돌거나 Gradle이 사라진 뒤 러너가 아직 끝나지 않았으면, 뒤에 뜬 러너가 앞 러너의 실행 디렉터리와 인자 파일을
 * 지우거나 덮어씀. 그래서 러너는 작업 디렉터리에 무엇이든 쓰기 전에 이 잠금을 잡고, 못 잡으면 아무것도 건드리지 않고 멈춤.
 * `mutate` 태스크는 러너를 띄우기 전에 같은 잠금이 비어 있는지 확인함.
 *
 * 같은 JVM 안에서도 두 번 잡을 수 없음. 같은 파일을 다른 경로(링크·대소문자)로 가리켜도 OS 잠금은 같은 파일에 걸림.
 *
 * 잠금 파일은 `clean`이 지우지 않는 곳(`.gradle/mutakt/locks`)에 둠. OS 잠금은 이름이 아니라 열린 파일에 걸려서, 쥐고 있는
 * 동안 파일이 지워지고 같은 이름으로 다시 생기면 다른 프로세스가 새 파일을 잠글 수 있음. Windows에서는 지우기를 허용하지
 * 않고 열어 쥐는 동안 지워지지 않음. 잠근 뒤 무작위 값을 그 파일에 써서 이름으로 다시 읽어, 그사이 이름이 다른 파일로
 * 바뀌었으면 잠근 것으로 보지 않음. POSIX에서 쥐는 동안 잠금 파일이 지워지는 것은 막지 못함.
 *
 * 잠금은 OS가 프로세스와 함께 풂. 강제로 끝난 러너의 잠금은 남지 않음. mutakt끼리만 지키는 잠금이라 일반 컴파일이나
 * 다른 빌드는 막지 않음.
 */
internal class WorkDirLock private constructor(private val channel: FileChannel, private val lock: FileLock) : Closeable {
    override fun close() {
        try {
            lock.release()
        } finally {
            channel.close()
        }
    }

    companion object {
        /** 러너가 늘 잡는, 작업 디렉터리 안의 잠금 파일 이름. `mutate` 태스크도 확인함. 러너가 지우는 `run-*`와 겹치지 않음. */
        const val FILE_NAME = ".runner.lock"

        /** [file]을 잠금. 다른 프로세스나 이 JVM의 다른 곳이 쥐고 있으면 null. */
        fun acquire(file: File): WorkDirLock? {
            val path = file.toPath().toAbsolutePath().normalize()
            Files.createDirectories(path.parent)
            val channel = FileChannel.open(path, *lockOpenOptions())
            try {
                val lock = try {
                    channel.tryLock(LOCK_POSITION, 1, false)
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (lock != null && holdsName(channel, path)) return WorkDirLock(channel, lock)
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

        /** 쥔 파일에 무작위 값을 쓰고 [path]로 다시 읽어, 이름이 아직 그 파일을 가리키는지 확인함. */
        private fun holdsName(channel: FileChannel, path: Path): Boolean {
            val nonce = UUID.randomUUID().toString().toByteArray(Charsets.US_ASCII)
            channel.truncate(0)
            channel.write(ByteBuffer.wrap(nonce), 0)
            channel.force(false)
            return runCatching { Files.readAllBytes(path).contentEquals(nonce) }.getOrDefault(false)
        }

        /** Windows에서는 쥐는 동안 지워지지 않게 지우기 공유를 허용하지 않음. */
        private fun lockOpenOptions(): Array<OpenOption> {
            val options = mutableListOf<OpenOption>(StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            if (System.getProperty("os.name").startsWith("Windows")) {
                runCatching { Class.forName("com.sun.nio.file.ExtendedOpenOption").getField("NOSHARE_DELETE").get(null) as OpenOption }
                    .getOrNull()?.let(options::add)
            }
            return options.toTypedArray()
        }
    }
}
