package dev.mutakt.runner

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Base64

/**
 * 테스트 JVM이 읽는 클래스의 지문. 만들 때와 내용이 달라지면 [checkUnchanged]가 판정을 멈춤.
 *
 * 테스트 JVM은 빌드 디렉터리의 클래스를 그 자리에서 읽음. 같은 프로젝트의 다른 빌드나 테스트가 띄운 중첩 Gradle
 * 빌드(`@QuarkusTest` 등)가 실행 중에 변이 없이 다시 컴파일할 수 있음. 그러면 그 뒤 변이체는 모두 살아남은 것처럼 보임.
 *
 * 디렉터리에서는 클래스 파일만 봄. 테스트가 리소스 디렉터리에 쓰는 파일은 판정과 무관함. jar는 [rootDir] 안과 [copyRoot](클래스패스
 * 복사본) 아래의 것을 봄. 복사하지 않은 Gradle 저장소 jar는 보지 않음. 내용 주소로 고정된 파일임.
 *
 * @param copyRoot 클래스패스 복사본의 루트. 그 아래의 항목은 빌드 디렉터리가 [rootDir] 밖이어도 지켜봄. 매핑된 경로와 이 값은
 *   둘 다 실제 경로여야 함.
 */
internal class ClassFingerprint(classpath: List<File>, rootDir: File, copyRoot: File? = null) {
    private val roots = classpath.map(File::toPath).filter {
        Files.isDirectory(it) || it.startsWith(rootDir.toPath()) || (copyRoot != null && it.startsWith(copyRoot.toPath()))
    }

    /** 마지막으로 본 크기와 수정 시각. */
    private var seen = scan()

    /** 만들 때 내용의 해시. 비교 기준임. */
    private val hashes = seen.keys.associateWith(::hash)

    /**
     * 만들 때와 내용이 다른 파일이 있으면 [IllegalStateException]을 던짐.
     *
     * 크기나 수정 시각이 바뀐 파일만 내용을 읽음. 같은 내용으로 다시 쓴 파일은 바뀐 것으로 보지 않음. 같은 소스를 변이를
     * 넣어 다시 컴파일하면(중첩 빌드 등) 내용은 같고 시각만 바뀜.
     */
    @Synchronized
    fun checkUnchanged() {
        val current = scan()
        val changed = (seen.keys + current.keys).firstOrNull { current[it] != seen[it] && hash(it) != hashes[it] }
        check(changed == null) {
            "mutakt: classes the tests load changed during the run ($changed), so later verdicts would be wrong. " +
                "Another build of this project may have run, or a test may start a nested Gradle build " +
                "that recompiles without mutants."
        }
        seen = current
    }

    private fun scan(): Map<Path, Stamp> {
        val stamps = HashMap<Path, Stamp>()
        for (root in roots) {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (file == root || file.toString().endsWith(".class")) {
                        stamps[file] = Stamp(attributes.size(), attributes.lastModifiedTime())
                    }
                    return FileVisitResult.CONTINUE
                }

                // 없는 경로는 건너뜀. Kotlin만 쓰는 모듈의 build/classes/java/main처럼 클래스패스에는 없는 디렉터리가
                // 흔함. 기본 동작대로 예외를 던지면 거의 모든 프로젝트에서 러너가 시작하자마자 멈춤. 그런 경로도 계속
                // 살펴 나중에 생긴 클래스를 잡음. 도중에 지워진 파일도 빠진 채로 남아 바뀐 것으로 잡힘.
                override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
            })
        }
        return stamps
    }

    /** 파일 내용의 해시. 지워져 읽지 못하면 `null`. 러너는 Java 11에서도 돌아서 JDK 17의 `HexFormat` 대신 Base64로 적음. */
    private fun hash(file: Path): String? = runCatching {
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    }.getOrNull()

    private data class Stamp(val size: Long, val modified: FileTime)
}
