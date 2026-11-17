package dev.mutakt.runner

/** 테스트를 한 번 돌린 결과. */
sealed interface RunResult {
    /** 바깥 클래스를 통해서만 도는 중첩 클래스를 빼고 나니 선택할 테스트 클래스가 없음. */
    data object NoTestClasses : RunResult
    /** 끝까지 돌았음. 건너뛰거나 중단된 테스트는 어느 쪽에도 세지 않음. */
    data class Finished(val succeeded: Long, val failed: Long, val failedTests: List<String> = emptyList()) : RunResult

    /** 시간 제한을 넘겨 멈춤. */
    data object TimedOut : RunResult

    /**
     * 시간 제한을 넘겼는데 별도 빌드의 Test 태스크가 테스트를 시작하지 않았음. Gradle 실행 방식만. 변이 코드가 돌지 않아
     * 판정 근거가 아님.
     */
    data object TimedOutBeforeTests : RunResult

    /** 결과를 남기지 못하고 끝남. 테스트나 대상 코드가 `System.exit`을 부른 경우 등임. */
    data class Crashed(val exitCode: Int) : RunResult
}

/** 테스트를 모두 건너뛴 결과와 구별하는 테스트 JVM의 결과 파일 값. */
internal const val NO_TEST_CLASSES_RESULT = "no-test-classes"
