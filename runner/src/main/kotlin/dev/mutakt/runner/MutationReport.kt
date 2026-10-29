package dev.mutakt.runner

import dev.mutakt.compiler.Mutant
import java.io.File

/**
 * 변이체 하나의 판정.
 *
 * `KILLED`는 테스트가 하나라도 실패해 변이를 잡은 것, `SURVIVED`는 모든 테스트가 통과해 놓친 것임.
 * `TIMED_OUT`은 끝나지 않은 것이고, 무한 루프도 동작이 달라진 것이라 잡은 것으로 셈.
 */
enum class Status { KILLED, SURVIVED, TIMED_OUT }

data class MutantResult(val mutant: Mutant, val status: Status) {
    val id get() = mutant.id
}

/**
 * 판정 결과 파일. 러너가 쓰고 Gradle 플러그인이 읽어 요약함.
 *
 * 변이체 하나를 판정할 때마다 탭 구분 한 줄을 덧붙임. 도중에 JVM이 끝나도 앞의 판정이 남아서, 다음 실행이
 * 이 파일을 읽고 남은 변이체부터 이어 감. 열은 id·연산자·파일·줄·판정 순이고 머리글은 없음.
 */
object MutationReport {
    fun append(report: File, mutant: Mutant, status: Status) {
        report.parentFile?.mkdirs()
        report.appendText("${mutant.id}\t${mutant.operator}\t${mutant.file}\t${mutant.line}\t$status\n")
    }

    /** 파일이 없으면 빈 목록. 처음 실행하는 경우임. */
    fun read(report: File): List<MutantResult> {
        if (!report.exists()) return emptyList()
        return report.readLines().filter { it.isNotBlank() }.map { line ->
            val (id, operator, file, number, status) = line.split('\t')
            MutantResult(Mutant(id.toLong(), operator, file, number.toInt()), Status.valueOf(status))
        }
    }
}
