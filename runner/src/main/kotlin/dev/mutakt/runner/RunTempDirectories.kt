package dev.mutakt.runner

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.nio.file.attribute.UserPrincipal
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.random.Random

/**
 * 실행마다 [base] 안에 만드는 임시 디렉터리와 그 소유 기록.
 *
 * 기록은 `build/`가 아니라 임시 디렉터리 옆, 사용자마다 따로 둔 디렉터리([ledgerFor])에 둠. 강제로 끝난 러너의 임시
 * 디렉터리를 `clean` 뒤에도 다음 러너가 찾아 지움. 기록 하나는 빈 파일 하나이고 이름에 모든 내용을 담아 반만 쓰인
 * 기록이 없음.
 *
 * 기록은 `<디렉터리 이름>_<pid>_<시작 시각>_<호스트>_<식별자>_<토큰>` 형식임. 지우는 대상은 늘 `[base]/<디렉터리 이름>`
 * 이라 기록으로 다른 경로를 가리킬 수 없음. 다음을 모두 만족할 때만 지움.
 * - 기록한 러너가 같은 호스트에서 이미 끝났고, 같은 이름에 살아 있는 러너의 기록이 없음.
 * - 기록 파일과 디렉터리의 소유자가 이 러너의 사용자임.
 * - 디렉터리가 링크가 아니고 식별자([identity])가 기록과 같음.
 * - 디렉터리 자체에 붙여 둔 무작위 토큰([OWNER_ATTRIBUTE])이 기록과 같음. 식별자(inode·파일 ID)는 지운 뒤 다시 쓰일 수
 *   있어, 같은 이름으로 다시 만든 디렉터리는 토큰이 없어 지우지 않음. 토큰은 사용자 정의 속성(Linux·macOS의 xattr,
 *   Windows의 대체 데이터 스트림)이라 디렉터리 목록에 보이지 않아, 테스트는 여전히 빈 임시 디렉터리를 받음.
 *
 * 기록하지 못하면(기록 디렉터리를 쓸 수 없거나, 파일 시스템이 사용자 정의 속성·안정된 식별자를 지원하지 않음) 그
 * 디렉터리는 기록 없이 씀. 실행이 끝나면 똑같이 지우지만, 러너가 강제로 끝나면 남음. 디렉터리를 만든 뒤 기록을 쓰기
 * 전에 러너가 끝나도 마찬가지임.
 */
internal class RunTempDirectories(
    private val base: Path,
    private val cleanupWaitMillis: Long = 1_000,
    /** 경고를 내보내는 곳. 기본은 표준 오류. */
    private val warn: (String) -> Unit = System.err::println,
    /** 기록 실패를 이미 알렸는지. 기본은 러너 프로세스마다 하나라서 실행마다 되풀이하지 않음. */
    private val warned: AtomicBoolean = RECORD_FAILURE_WARNED,
) {
    private val self: UserPrincipal? = currentUser(base)
    private val ledger: Path? = self?.let { openLedger(base, it) }

    /** 강제로 끝난 실행의 임시 디렉터리를 다음 러너가 찾을 수 있게 기록하는지. */
    val tracked: Boolean get() = ledger != null

    /**
     * [base] 안에 새 임시 디렉터리를 만들고 되도록 기록함. 기록 디렉터리는 쓸 수 있는데 이 디렉터리만 기록하지 못하면
     * 러너 프로세스마다 한 번 경고하고 기록 없이 씀.
     */
    fun create(): Path {
        val dir = createShortTempDirectory(base)
        val ledger = ledger ?: return dir
        if (runCatching { record(ledger, dir) }.getOrDefault(false)) return dir
        if (warned.compareAndSet(false, true)) {
            warn("mutakt: cannot record run temp folder $dir; it is left behind if the run is killed")
        }
        return dir
    }

    private fun record(ledger: Path, dir: Path): Boolean {
        val token = ByteArray(16).also(RANDOM::nextBytes).joinToString("") { "%02x".format(it) }
        if (!writeToken(dir, token)) return false
        val id = identity(dir) ?: return false
        val start = SELF.info().startInstant().map { it.toEpochMilli().toString() }.orElse("x")
        Files.createFile(ledger.resolve(listOf(dir.fileName, SELF.pid(), start, HOST, id, token).joinToString("_")))
        return true
    }

    /** 이 러너가 만든 [dir]을 지움. 다 지운 뒤에만 기록을 지워 다음 러너가 다시 시도하게 함. */
    fun release(dir: Path, deadline: Long = deadlineAfter(cleanupWaitMillis)) {
        if (deleteUntil(dir, deadline)) forget(dir.fileName.toString())
    }

    /** 끝난 러너가 남긴 임시 디렉터리를 지움. 확인하지 못한 것은 남겨 둠. */
    fun reclaimAbandoned() {
        val ledger = ledger ?: return
        val self = self ?: return
        val records = runCatching { Files.newDirectoryStream(ledger).use { it.toList() } }.getOrDefault(emptyList())
            .mapNotNull { record -> Record.parse(record) }
        // 같은 이름을 살아 있는 러너가 다시 쓰고 있으면 그 이름은 건드리지 않음.
        val inUse = records.filter { it.host != HOST || ownerAlive(it.pid, it.start) }.map { it.name }.toSet()
        for (record in records) {
            if (record.name in inUse) continue
            if (runCatching { Files.getOwner(record.file, LinkOption.NOFOLLOW_LINKS) }.getOrNull() != self) continue
            val dir = base.resolve(record.name)
            val attributes = runCatching {
                Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()
            val ours = attributes != null && attributes.isDirectory && !attributes.isSymbolicLink && !attributes.isOther &&
                runCatching { Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS) }.getOrNull() == self &&
                identity(dir) == record.id && readToken(dir) == record.token
            // 디렉터리가 없거나 같은 것으로 확인되지 않으면 그 디렉터리는 두고 기록만 지움.
            if (!ours || deleteUntil(dir, deadlineAfter(cleanupWaitMillis))) runCatching { Files.delete(record.file) }
        }
    }

    private fun forget(name: String) {
        val ledger = ledger ?: return
        runCatching {
            Files.newDirectoryStream(ledger, "${name}_${SELF.pid()}_*").use { records -> records.forEach(Files::delete) }
        }
    }

    private class Record(
        val file: Path, val name: String, val pid: String, val start: String, val host: String, val id: String, val token: String,
    ) {
        companion object {
            fun parse(file: Path): Record? {
                val fields = file.fileName.toString().split('_')
                if (fields.size != 6 || !SHORT_NAME.matches(fields[0]) || !TOKEN.matches(fields[5])) return null
                return Record(file, fields[0], fields[1], fields[2], fields[3], fields[4], fields[5])
            }
        }
    }

    companion object {
        /** 기록 디렉터리 이름의 앞부분. 뒤에 사용자를 가리는 값이 붙음. [SHORT_NAME]과 겹치지 않음. */
        const val LEDGER_PREFIX = "mutakt-runs-"

        /** [createShortTempDirectory]가 짓는 이름. */
        val SHORT_NAME = Regex("[1-9][0-9a-z]{3}")

        private val SELF: ProcessHandle = ProcessHandle.current()

        private val RANDOM = SecureRandom()

        private val RECORD_FAILURE_WARNED = AtomicBoolean(false)

        /** 디렉터리에 붙이는 소유 토큰의 사용자 정의 속성 이름. */
        const val OWNER_ATTRIBUTE = "mutakt.owner"

        private val TOKEN = Regex("[0-9a-f]{32}")

        /** [path] 자체(링크면 링크)에 [token]을 붙임. 지원하지 않거나 실패하면 거짓. */
        fun writeToken(path: Path, token: String): Boolean = runCatching {
            val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?: return false
            view.write(OWNER_ATTRIBUTE, ByteBuffer.wrap(token.toByteArray(Charsets.US_ASCII)))
            readToken(path) == token
        }.getOrDefault(false)

        /** [path]에 붙은 토큰. 없거나 읽지 못하면 null. 속성의 크기를 먼저 보아 큰 값을 읽지 않음. */
        fun readToken(path: Path): String? = runCatching {
            val view = Files.getFileAttributeView(path, UserDefinedFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                ?: return null
            if (view.size(OWNER_ATTRIBUTE) != 32) return null
            val buffer = ByteBuffer.allocate(32)
            view.read(OWNER_ATTRIBUTE, buffer)
            String(buffer.array(), 0, buffer.position(), Charsets.US_ASCII).takeIf { TOKEN.matches(it) }
        }.getOrNull()

        private val HOST: String = hash(
            System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME")
                ?: runCatching { File("/proc/sys/kernel/hostname").readText().trim() }.getOrNull()
                ?: runCatching { File("/etc/hostname").readText().trim() }.getOrNull() ?: "",
        ).take(8)

        private val PRIVATE_TO_OTHERS = setOf(
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
        )

        /** 이 러너의 사용자가 [base]에 둘 기록 디렉터리. 사용자를 알아내지 못하면 null. */
        fun ledgerFor(base: Path): Path? = currentUser(base)?.let { ledgerPath(base, it) }

        private fun ledgerPath(base: Path, user: UserPrincipal) = base.resolve(LEDGER_PREFIX + hash(user.name).take(12))

        /**
         * 이 러너의 사용자가 쓰는 기록 디렉터리. 없으면 소유자만 쓰도록 만듦. 링크이거나, 소유자가 이 사용자가 아니거나,
         * POSIX에서 다른 사용자에게 열려 있거나, 쓸 수 없으면 쓰지 않음(null). 함께 쓰는 `/tmp`에서 남이 먼저 만든
         * 같은 이름을 따르지 않음.
         */
        private fun openLedger(base: Path, self: UserPrincipal): Path? = runCatching {
            val ledger = ledgerPath(base, self)
            try {
                Files.createDirectory(ledger, *ownerOnly(base))
            } catch (_: FileAlreadyExistsException) {
                // 이미 있으면 아래에서 확인함.
            }
            val attributes = Files.readAttributes(ledger, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val usable = attributes.isDirectory && !attributes.isSymbolicLink && !attributes.isOther &&
                Files.getOwner(ledger, LinkOption.NOFOLLOW_LINKS) == self &&
                ("posix" !in base.fileSystem.supportedFileAttributeViews() ||
                    Files.getPosixFilePermissions(ledger, LinkOption.NOFOLLOW_LINKS).none { it in PRIVATE_TO_OTHERS }) &&
                Files.isWritable(ledger) && supportsTokens(base)
            ledger.takeIf { usable }
        }.getOrNull()

        /** [base]의 디렉터리에 토큰을 붙이고 다시 읽을 수 있는지. 못 하면 강제로 끝난 실행의 디렉터리를 확인할 수 없음. */
        private fun supportsTokens(base: Path): Boolean = runCatching {
            val probe = Files.createTempDirectory(base, "mutakt-token")
            try {
                writeToken(probe, "0".repeat(32))
            } finally {
                Files.deleteIfExists(probe)
            }
        }.getOrDefault(false)

        /** 이 러너의 사용자. [base]에 새로 만든 파일의 소유자로 알아냄. Windows의 관리자 권한 실행도 그대로 맞음. */
        private fun currentUser(base: Path): UserPrincipal? = runCatching {
            val probe = Files.createTempFile(base, "mutakt-owner", ".probe")
            try {
                Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS)
            } finally {
                Files.deleteIfExists(probe)
            }
        }.getOrNull()

        /**
         * 디렉터리 [dir]의 식별자. 읽지 못하면 null이고, 그 디렉터리는 기록하지 않음.
         *
         * - Windows: 볼륨 일련번호와 128비트 파일 ID([WindowsFiles.fileId])에 만든 시각을 더함. 만든 시각만으로는 NTFS
         *   터널링이 같은 이름으로 다시 만든 디렉터리에 옛 시각을 물려줄 수 있어 쓰지 않음.
         * - 그 밖: 파일 키(장치·inode). 파일 시스템은 지운 inode를 다시 쓸 수 있어, 이것만으로 같은 디렉터리라고 보지 않고
         *   디렉터리에 붙인 토큰([OWNER_ATTRIBUTE])도 함께 확인함.
         */
        fun identity(dir: Path): String? {
            val attributes = runCatching {
                Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull() ?: return null
            val key = if (WindowsFiles.available) {
                WindowsFiles.fileId(dir)?.let { "id:$it;created:${attributes.creationTime().toInstant()}" }
            } else {
                attributes.fileKey()?.let { "key:$it" }
            }
            return key?.let { hash(it).take(32) }
        }

        private fun hash(text: String) =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /**
         * [pid]·[start]로 기록한 러너가 아직 살아 있을 수 있는지. 시작 시각을 모르면 살아 있다고 봄. 다른 실행의 디렉터리를
         * 지우는 것보다 남기는 편이 안전함.
         */
        fun ownerAlive(pid: String, start: String): Boolean {
            val handle = pid.toLongOrNull()?.let { ProcessHandle.of(it).orElse(null) } ?: return false
            if (!handle.isAlive) return false
            val recorded = start.toLongOrNull() ?: return true
            val actual = handle.info().startInstant().orElse(null)?.toEpochMilli() ?: return true
            // 시작 시각을 읽는 방법에 따라 조금 어긋날 수 있어 1초 안이면 같은 프로세스로 봄.
            return abs(actual - recorded) < 1000
        }

        fun deadlineAfter(millis: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)

        fun deadlineAfterOneSecond() = deadlineAfter(1_000)

        /**
         * [path]를 [deadline]까지 되풀이해 지움. 다 지웠으면 참.
         *
         * Windows는 JVM 종료를 알린 직후에도 bootstrap jar 등의 파일 핸들을 잠깐 쥐고 있을 수 있음. 오래 잠긴 파일은
         * 계속 기다리지 않고 남겨 다음 러너가 다시 정리함.
         */
        fun deleteUntil(path: Path, deadline: Long): Boolean {
            while (true) {
                deleteWithoutFollowingLinks(path)
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return true
                if (Thread.currentThread().isInterrupted || System.nanoTime() >= deadline) return false
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }

        private fun ownerOnly(parent: Path): Array<FileAttribute<*>> =
            if ("posix" in parent.fileSystem.supportedFileAttributeViews()) {
                arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } else {
                emptyArray()
            }

        /**
         * [parent] 안에 이름이 4자인 새 디렉터리를 만듦. 이미 있는 이름이면 다른 이름으로 다시 만들어서, 남이 만든
         * 디렉터리를 쓰지 않음.
         *
         * 유닉스 도메인 소켓의 경로는 100자 남짓까지만 됨. 테스트가 이 안에 만드는 경로는 `test`에서보다 5자(구분자와
         * 이름)만 길어짐. 길이가 실행마다 같아서, 한도에 걸리는 테스트는 변이체 없는 실행에서부터 실패하고 변이체를 잘못
         * 잡지 않음.
         *
         * 이름을 더 줄이지 않음. 다른 프로그램과 같이 쓰는 디렉터리이고, 다 지우지 못한 실행의 디렉터리도 쌓일 수
         * 있음. 이름이 모자라면 빈 이름을 찾느라 끝나지 않음.
         *
         * 시스템 임시 디렉터리는 다른 사용자도 써서, POSIX에서는 `createTempDirectory`처럼 소유자만 들어갈 수 있게 만듦.
         */
        fun createShortTempDirectory(parent: Path): Path {
            val ownerOnly = ownerOnly(parent)
            while (true) {
                // 36진수 네 자리 중 첫 자리가 1~9인 수(41만여 개). 숫자로 시작해 Windows가 장치에 쓰는 이름(`com1` 등)이 되지 않음.
                val name = Random.nextInt(36 * 36 * 36, 10 * 36 * 36 * 36).toString(36)
                try {
                    return Files.createDirectory(parent.resolve(name), *ownerOnly)
                } catch (e: FileAlreadyExistsException) {
                    // 다른 이름으로 다시 만듦.
                }
            }
        }
    }
}
