package dev.mutakt.runner

import java.io.File

/**
 * 변이체 하나의 판정.
 *
 * `KILLED`는 격리된 재실행에서 같은 실패가 재현되고 앞뒤 원본 실행이 통과한 것임.
 * `SURVIVED`는 실패한 테스트가 없는 것임. 건너뛰거나 중단된 테스트는 실패로 세지 않음.
 * `TIMED_OUT`은 끝나지 않은 것이고, 무한 루프도 동작이 달라진 것이라 잡은 것으로 셈.
 * `CRASHED`는 결과 없이 JVM이 종료된 것, `UNSTABLE`은 실패 검증이 일치하지 않은 것으로 점수를 확정하지 않음.
 */
enum class Status { KILLED, SURVIVED, TIMED_OUT, CRASHED, UNSTABLE }

data class MutantResult(val mutant: Mutant, val status: Status, val killedBy: List<String> = emptyList()) {
    val id get() = mutant.id
}

/**
 * 판정 결과 파일. 러너가 쓰고 Gradle 플러그인이 읽어 요약함.
 *
 * 변이체 하나를 판정할 때마다 탭 구분 한 줄을 덧붙임. 열은 id·연산자·파일·줄·판정·열 번호 순이고 머리글은 없음.
 *
 * 열 번호는 맨 끝에 두어 앞 열의 자리를 지킴. 판정을 다섯째 열로 읽는 스크립트가 그대로 돎.
 */
object MutationReport {
    fun append(report: File, mutant: Mutant, status: Status, killedBy: List<String> = emptyList()) {
        report.parentFile?.mkdirs()
        val failures = killedBy.joinToString("") { "\t${escapeField(it)}" }
        report.appendText("${mutant.id}\t${mutant.operator}\t${mutant.file}\t${mutant.line}\t$status\t${mutant.column}$failures\n")
    }

    /** 파일이 없으면 빈 목록. */
    fun read(report: File): List<MutantResult> {
        if (!report.exists()) return emptyList()
        return report.readLines().filter { it.isNotBlank() }.map { line ->
            val fields = line.split('\t')
            val (id, operator, file, number, status) = fields
            MutantResult(Mutant(id, operator, file, number.toInt(), fields[5].toInt()), Status.valueOf(status), fields.drop(6).map(::unescapeField))
        }
    }
}
