package dev.mutakt.gradle

import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty

/** 빌드 스크립트의 `mutakt { … }` 설정. */
abstract class MutaktExtension {
    /** Optional absolute project path of a direct Kotlin/JVM dependency judged by this project's tests. */
    abstract val targetProject: Property<String>

    /** auto: Android·훅·클래스 분할에 Gradle Test 사용. gradle: 항상 실제 Test 실행. junit: 직접 Launcher 실행. */
    abstract val testExecution: Property<String>

    /** 기준 실행 로그 표시용 문자셋. auto는 UTF-8 우선 혼합 해석, 이름을 주면 그 문자셋으로 읽음. 원본 로그는 그대로 남음. */
    abstract val logCharset: Property<String>

    /**
     * 테스트 JVM을 동시에 몇 개까지 띄울지. 기본값은 1(한 번에 하나).
     *
     * 2 이상이면 JVM마다 테스트 전체를 서로 다른 변이체로 동시에 돌림. 같은 테스트가 여러 JVM에서 동시에 돌아서,
     * 고정된 파일·포트·DB를 쓰는 테스트는 서로 부딪쳐 판정이 틀릴 수 있음. Gradle `test`의 `maxParallelForks`는
     * 테스트 클래스를 나눠 돌려 같은 테스트가 겹치지 않으므로, 거기서 안전해도 여기서는 아닐 수 있음.
     * 위험과 판단 방법은 README의 「Parallel runs」 절에 있음.
     */
    abstract val maxParallelForks: Property<Int>

    /**
     * 실패한 변이체를 변이체 없는 실행 사이에서 연달아 다시 돌리는 횟수(1~5). 기본값 2. 모두 첫 실패와 같아야 `KILLED`임.
     *
     * 1이면 한 번만 다시 돌림. 그러면 ① 우연히 겹친 간헐 실패(변이체당 확률 약 p^2(1-p)^2)와 ② 통과한 실행이 남긴
     * 상태로 다음 실행이 실패하고 실패한 실행이 그 상태를 치워 결과가 번갈아 바뀌는 테스트가 틀린 `KILLED`를 만듦. ②는
     * 순서가 정해져 있어 모든 변이체가 `KILLED`가 될 수 있고 두 번 돌려 비교해도 잡히지 않음. 2 이상이면 ②를 `UNSTABLE`로
     * 잡고 ①을 p^(n+1)로 줄임. 비용은 처음 실패한 변이체마다 테스트 n+2회임.
     */
    abstract val failureRepeats: Property<Int>

    /** Optional budget for configured test JVM slots across mutation runs; excludes Gradle and helper JVMs. */
    abstract val maxConcurrentTestProcesses: Property<Int>

    /**
     * 실행 전에 복사해 둘 테스트 클래스패스의 바이트 상한. 기본값 1 GiB. 넘으면 `mutate`가 실패함.
     *
     * 러너는 바뀔 수 있는 클래스패스 항목(모든 디렉터리, Gradle 의존성 저장소 밖의 jar)과 `-javaagent` jar, AGP 테스트 설정이
     * 가리키는 빌드 루트 안의 파일을 복사하고 테스트는 그 복사본을 읽음. 다른 빌드가 실행 중에 클래스를 지웠다 다시 써도 판정이
     * 바뀌지 않게 함. 원본으로 대신 돌리는 일은 없음. 상한은 이 모두를 셈.
     */
    abstract val snapshotMaxBytes: Property<Long>

    /** 실행 전에 복사해 둘 테스트 클래스패스의 파일 수 상한. 기본값 200,000. 넘으면 `mutate`가 실패함([snapshotMaxBytes]). */
    abstract val snapshotMaxFiles: Property<Long>

    /**
     * 값이 바뀌어도 `mutate`를 다시 돌리지 않을 환경 변수의 이름. `*`는 아무 글자나 맞음. 기본값은 빈 집합.
     *
     * 에이전트·IDE 세션 변수(`CLAUDE_*`, `CODEX_*`, `PASEO_*`, `VSCODE_*` 등)와 셸 변수는 늘 빠지고, 여기 적은 이름이 더해짐.
     * 테스트 JVM은 이 변수를 그대로 받음. 테스트가 읽지 않는 변수에만 쓸 것. 테스트가 읽는 변수를 넣으면 값이 바뀌어도
     * 이전 판정을 재사용해 틀린 점수가 남음.
     */
    abstract val ignoredEnvironmentVariables: SetProperty<String>
}
