package dev.mutakt.runner

import java.io.File
import java.security.MessageDigest

/**
 * `mutate` 태스크와 러너가 함께 쓰는 잠금 파일의 경로. Gradle 플러그인의 `MutateLockFiles`와 같은 규칙이어야 함(두 모듈의
 * 시험이 같은 입력에 같은 키를 확인함).
 *
 * 작업 디렉터리 [workDir]의 정규 경로를 SHA-256으로 줄인 앞 16자를 키로, 빌드 루트 [rootDir]의 `.gradle/mutakt/locks`에 둠.
 * `clean`이 지우지 않는 곳임. 직접 띄운 러너는 `mutate`와 같은 `--root-dir`·`--work-dir`을 받아야 같은 잠금을 씀.
 */
internal class MutateLockPaths(rootDir: File, workDir: File) {
    private val dir = File(rootDir, ".gradle/mutakt/locks")
    private val key = key(workDir)

    /** `mutate` 태스크가 결과 파일을 지우거나 인자 파일을 쓰기 전부터 러너가 끝날 때까지 쥐는 잠금. */
    val task = File(dir, "$key.mutate.lock")

    companion object {
        fun key(workDir: File): String = keyOf(workDir.canonicalFile.path)

        /** 정규 경로 [canonicalPath]의 UTF-8 바이트를 SHA-256으로 줄인 앞 16자. */
        fun keyOf(canonicalPath: String): String = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
    }
}
