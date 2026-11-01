package dev.mutakt.runner

/** 테스트를 한 번 돌린 결과. */
sealed interface RunResult {
    /** 끝까지 돌았음. 건너뛰거나 중단된 테스트는 어느 쪽에도 세지 않음. */
    data class Finished(val succeeded: Long, val failed: Long) : RunResult

    /** 시간 제한을 넘겨 멈춤. */
    data object TimedOut : RunResult

    /** 결과를 남기지 못하고 끝남. 테스트나 대상 코드가 `System.exit`을 부른 경우 등임. */
    data class Crashed(val exitCode: Int) : RunResult
}
