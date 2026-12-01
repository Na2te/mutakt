package dev.mutakt.runner

/** 테스트를 한 번 돌린 결과. */
sealed interface RunResult {
    /** 실행할 테스트 클래스 파일이 없음. Gradle 실행에서 NO-SOURCE인 경우도 포함함. */
    data object NoTestClasses : RunResult
    /** Test inputs were present but the framework discovered no tests or test containers. */
    data object NoTestsDiscovered : RunResult
    /** `test` 태스크의 `onlyIf` 조건이 거짓이라 별도 빌드가 태스크를 건너뜀. Gradle 실행 방식만. 테스트가 하나도 돌지 않았음. */
    data object TestTaskSkipped : RunResult

    /** 끝까지 돌았음. 건너뛰거나 중단된 테스트는 어느 쪽에도 세지 않음. */
    data class Finished(val succeeded: Long, val failed: Long, val failedTests: List<String> = emptyList()) : RunResult

    data class InvalidResult(val reason: String) : RunResult

    /** 시간 제한을 넘겨 멈춤. */
    data object TimedOut : RunResult

    /**
     * 시간 제한을 넘겼는데 별도 빌드의 Test 태스크가 테스트를 시작하지 않았음. Gradle 실행 방식만. 변이 코드가 돌지 않아
     * 판정 근거가 아님.
     */
    data object TimedOutBeforeTests : RunResult

    /**
     * 별도 빌드가 스스로 멈춰 결과를 남기지 못함. Gradle 실행 방식만. [cause]는 init script가 [GRADLE_STOP]에 적은 값임.
     * 변이 코드의 동작이 아니라 Gradle의 제한이라 판정 근거가 아님.
     *
     * @param taskTimeoutMillis [GradleStop.TASK_TIMEOUT]일 때 `test` 태스크의 `timeout`(밀리초).
     */
    data class StoppedByGradle(val cause: GradleStop, val taskTimeoutMillis: Long?) : RunResult

    /**
     * 결과를 남기지 못하고 끝남. 테스트나 대상 코드가 `System.exit`을 부른 경우 등임.
     *
     * @param beforeTests 별도 빌드가 Test 태스크의 테스트를 시작하기 전에 끝남. Gradle 실행 방식만. 잠금 대기·메모리 부족·준비
     *   태스크 실패처럼 변이 코드가 돌지 않은 실패임.
     */
    data class Crashed(val exitCode: Int, val beforeTests: Boolean = false) : RunResult
}

/** 테스트를 모두 건너뛴 결과와 구별하는 테스트 JVM의 결과 파일 값. */
internal const val NO_TEST_CLASSES_RESULT = "no-test-classes"
internal const val NO_TESTS_DISCOVERED_RESULT = "no-tests-discovered"

/** `test` 태스크의 `onlyIf`가 거짓이라 건너뛴 실행의 결과 파일 값. */
internal const val TEST_TASK_SKIPPED_RESULT = "test-task-skipped"

/** 별도 빌드가 스스로 멈춘 이유. */
enum class GradleStop {
    /** 사용자가 `test` 태스크에 건 `timeout`이 지남. */
    TASK_TIMEOUT,

    /** 다른 Gradle 빌드가 쥔 잠금을 기다리다 시간이 지남(`LockTimeoutException`). */
    LOCK_TIMEOUT,
}

/** 별도 빌드가 스스로 멈췄을 때 init script가 실행 디렉터리에 남기는 기록의 파일 이름. `task-timeout<TAB><밀리초>` 또는 `lock-timeout`. */
internal const val GRADLE_STOP = "gradle-stop.txt"
