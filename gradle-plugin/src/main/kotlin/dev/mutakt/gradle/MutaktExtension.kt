package dev.mutakt.gradle

import org.gradle.api.provider.Property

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

    /** Optional budget for configured test JVM slots across mutation runs; excludes Gradle and helper JVMs. */
    abstract val maxConcurrentTestProcesses: Property<Int>
}
