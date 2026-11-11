package dev.mutakt.runner

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** 표시 이름에 탭·개행이 있어도 결과 파일의 행/열 경계를 깨지 않게 함. */
internal fun escapeField(value: String): String = value.replace("\\", "\\\\")
    .replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n")

internal fun unescapeField(value: String): String = Regex("""\\([\\tnr])""").replace(value) {
    when (it.groupValues[1]) { "t" -> "\t"; "n" -> "\n"; "r" -> "\r"; else -> "\\" }
}

/** halt/시간 초과에는 JUnit 요약이 없으므로 마지막으로 실행 중이던 테스트를 별도로 남김. */
internal class RunningTests(private val file: File) : TestExecutionListener {
    private val running = linkedMapOf<String, String>()

    @Synchronized
    override fun executionStarted(test: TestIdentifier) {
        if (!test.isTest) return
        running[test.uniqueId] = "${test.uniqueId} ${test.displayName}"
        save()
    }

    @Synchronized
    override fun executionFinished(test: TestIdentifier, result: TestExecutionResult) {
        if (!test.isTest) return
        running.remove(test.uniqueId)
        save()
    }

    private fun save() {
        // 선택적인 진단 때문에 파일 접근을 제한하는 테스트 자체가 실패하지 않게 함.
        runCatching {
            val next = File(file.parentFile, "running-tests.next")
            next.writeText(running.values.joinToString("\n", transform = ::escapeField))
            Files.move(next.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}
