# mutakt

[English](README.md) | 한국어

mutakt는 Kotlin 코드의 동작을 한 곳씩 바꿔 보고, 기존 테스트가 그 차이를 잡아내는지 확인하는 뮤테이션 테스트 도구입니다. 예를 들어 성인 기준을 `age >= 18`에서 `age > 18`로 바꾸면 18세에서만 결과가 달라집니다. 30세만 확인하는 테스트는 이 줄을 실행하고도 오류를 놓칩니다.

Kotlin 컴파일러 플러그인이 소스의 비교식, 반환값 등을 찾아 테스트용 클래스에 여러 변이체를 한 번에 컴파일합니다. 러너는 실행할 때마다 하나만 활성화하므로 변이체마다 다시 컴파일할 필요가 없습니다.

## Kotlin/JVM에서 시작하기

아래 예제는 Maven Central의 **mutakt 0.2.0**, Kotlin **2.4.21**, JDK **17**을 사용합니다. Gradle 래퍼가 있는 Kotlin/JVM 프로젝트에서 실행할 수 있습니다. [완성된 JVM 예제](examples/jvm/README.md)

**1.** `settings.gradle.kts`에서 플러그인과 일반 의존성을 찾는 저장소 양쪽에 Maven Central을 추가합니다.

```kotlin
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
```

**2.** 모듈의 `build.gradle.kts`에 플러그인을 적용합니다. JUnit Jupiter를 쓰는 예제의 전체 설정입니다.

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt") version "0.2.0"
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
```

**3.** `src/main/kotlin/Age.kt`에 함수를, `src/test/kotlin/AgeTest.kt`에 테스트를 작성합니다.

```kotlin
fun isAdult(age: Int) = age >= 18
```

```kotlin
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgeTest {
    @Test fun adult() = assertTrue(isAdult(30))
}
```

**4.** 일반 테스트를 실행한 뒤, 같은 테스트로 변이체를 판정합니다. Windows PowerShell에서는 `./gradlew` 대신 `.\gradlew.bat`를 쓸 수 있습니다.

```sh
./gradlew test
./gradlew mutate -Pmutakt=true
```

```text
mutakt: 4 mutants, 2 survived, score 50%
  survived  src/main/kotlin/Age.kt:1:29  ConditionalBoundary
  survived  src/main/kotlin/Age.kt:1:25  TrueReturn
```

30세에 대한 테스트는 비교 결과를 뒤집은 `NegateComparison`과 항상 거짓을 반환하는 `FalseReturn`을 잡습니다. 살아남은 두 변이체는 테스트에 어떤 입력이 빠졌는지 알려 줍니다.

| 살아남은 변이체 | 달라진 동작 | 이를 검출하는 테스트 |
|---|---|---|
| `ConditionalBoundary` | `age >= 18`이 `age > 18`이 됨 | `assertTrue(isAdult(18))` |
| `TrueReturn` | 모든 나이에 대해 참을 반환 | `assertFalse(isAdult(17))` |

`AgeTest.kt`에 `org.junit.jupiter.api.Assertions.assertFalse`를 import하고 두 검사를 테스트에 추가하면 네 변이체를 모두 잡습니다. 일반 `jar` 태스크가 만드는 JAR에는 원래 함수가 들어갑니다.

## 결과 읽기

mutakt는 먼저 변이를 모두 끈 원본으로 테스트를 실행합니다. 원본 테스트가 실패하면 그 로그를 남기고 판정을 중단합니다. 원본이 통과하면 변이체별로 전체 테스트를 실행합니다.

| 보고서의 판정 | 뜻 |
|---|---|
| `KILLED` | 변이체를 격리해 연달아 재실행했을 때 같은 테스트 실패와 성공·실패 개수가 재현됐고, 앞뒤의 원본 대조 실행이 모두 통과했습니다. |
| `SURVIVED` | 변이체를 켠 상태에서 실패한 테스트가 없었습니다. 변이 실행에서 건너뛰거나 중단된 테스트는 실패로 세지 않습니다. |
| `TIMED_OUT` | 단독으로 검증해도 두 차례 연속으로 제한 시간을 넘겼고, 매번 뒤따른 원본 대조 실행보다 적어도 네 배 오래 걸렸습니다. 점수에서는 검출로 셉니다. |
| `CRASHED` | 테스트 JVM이 결과를 남기지 않고 종료되는 등 판정에 필요한 결과를 얻지 못했습니다. |
| `UNSTABLE` | 반복 실행에서 실패가 달라지거나, 검증 중 원본 대조 실행이 실패했다가 회복하는 등 결과가 일관되지 않았습니다. |

**점수**는 `(KILLED + TIMED_OUT) × 100 / 전체 변이체 수`에서 소수점 이하를 버린 값입니다. 판정이 미확정이거나 카탈로그와 결과가 맞지 않으면 `score unavailable`을 표시하고 해당 행을 보고서에 남깁니다. 변이 지점이 없거나 판정할 테스트가 없는 경우에도 백분율을 내지 않습니다. 이 점수의 범위는 선택한 변이체이며, 실행된 소스 줄의 비율은 측정하지 않습니다.

Kotlin/JVM의 결과는 모듈의 `build/mutakt/` 아래에, Android 결과는 `build/mutakt/<variant>/` 아래에 있습니다.

| 파일 | 확인할 내용 |
|---|---|
| `report.tsv` | 변이체별 ID, 연산자, 파일, 줄, 판정, 열 순서의 여섯 필드와 실패한 테스트 ID. 헤더가 없고 줄과 열은 1부터 셉니다. |
| `run-metadata.tsv` | 실행 완료 여부, 실제 실행 모드, 테스트 JVM, 변이체 수, 점수 또는 점수를 낼 수 없는 이유 |
| `failures.tsv` | 실패가 기록된 변이체와 대조 실행의 시도 번호, 테스트 ID, 예외 유형, 확인된 테스트 코드 위치 |
| `catalog/mutants.tsv` | 컴파일러가 생성한 변이체와 소스 위치. 다른 모듈을 판정했다면 소스 모듈에서 찾습니다. |
| `catalog/scope.tsv`, `catalog/scope.sha256` | 변이에 포함·제외된 소스와 사유, 그리고 범위 기록을 검증하는 데 쓰는 정보 |

원본부터 실패하면 기본 작업 경로인 `build/tmp/mutate/baseline.log`를 확인하세요. JVM이 결과 없이 종료됐을 때는 보고서에 기록된 로컬 진단 로그를 확인할 수 있습니다. [보고서 형식](README.md#reading-the-results) · [실패 기록](README.md#assertion-failure-log)

## 어떤 코드를 바꾸나

| 연산자 | 예시 또는 동작 |
|---|---|
| `NegateComparison` | `<`와 `>=`, `<=`와 `>`를 서로 바꿉니다. |
| `ConditionalBoundary` | `<`와 `<=`, `>`와 `>=`를 서로 바꿉니다. |
| `NegateEquality` | `==`와 `!=`를 서로 바꿉니다. 지원하는 `when`의 키 비교도 대상입니다. |
| `RemoveBooleanNegation` | 명시적으로 쓴 Boolean 부정 `!a`나 `a.not()`에서 부정을 제거합니다. |
| `ReplaceArithmetic` | 부호 있는 기본 수치형의 `+`와 `-`, `*`와 `/`를 서로 바꾸고 `%`를 `*`로 바꿉니다. |
| `ReplaceLogical` | `&&`와 `\|\|`를 서로 바꿉니다. 바뀐 연산자의 단락 평가 규칙을 따릅니다. |
| `TrueReturn` | `Boolean` 반환값을 `true`로 바꿉니다. |
| `FalseReturn` | `Boolean` 반환값을 `false`로 바꿉니다. |
| `ZeroReturn` | null을 허용하지 않는 `Byte`, `Short`, `Int`, `Long`, `Float`, `Double` 반환값을 0으로 바꿉니다. |
| `NullReturn` | `String?`, `Int?`, `T?`처럼 null을 허용한다고 선언한 반환값을 `null`로 바꿉니다. |
| `RemoveUnitCall` | 반환형이 정확히 `Unit`인 일반 호출을 제거합니다. 수신 객체와 전달된 인자는 원래 순서대로 한 번씩 평가합니다. |

반환값을 바꾸는 변이체도 원래 반환식을 한 번 평가하므로 그 안에서 일어나는 호출과 예외가 보존됩니다. 컴파일러는 독립적으로 도달할 수 없는 분기나 결과가 같다고 증명할 수 있는 일부 변이를 제외합니다. 살아남은 변이체 중에는 원본과 같은 결과를 내는 경우도 있습니다. 테스트를 추가할 때는 어떤 입력에서 관찰할 수 있는 동작이 달라지는지 확인하세요.

함수에는 `@Suppress("mutakt")`, 파일 전체에는 `@file:Suppress("mutakt")`를 붙여 제외할 수 있습니다. 스마트 캐스트에 필요한 조건, 컴파일러가 만든 코드, 크기 제한으로 일부 변이를 생략한 메서드 등은 상세 연산자 설명과 범위 보고서에서 확인할 수 있습니다. [연산자별 적용 조건과 예외](README.md#mutation-operators)

## 테스트 실행 설정

기본값 `auto`는 단순한 JVM 테스트에서는 JUnit Platform을 직접 실행합니다. Gradle의 메서드 필터나 `--tests`, 테스트 리스너, `doFirst` 또는 `doLast`, `onlyIf`, 클래스 분할 등 Gradle 태스크의 동작이 필요하면 각 실행에서 원래 테스트 태스크를 호출합니다. Android 로컬 단위 테스트도 이 경로를 사용합니다. 실행을 마치면 `run-metadata.tsv`의 `execution_mode`에 실제 선택이 기록됩니다.

```kotlin
mutakt {
    testExecution.set("auto") // Gradle 태스크를 항상 사용하려면 "gradle"
    failureRepeats.set(2)    // 실패를 확인하는 단독 반복 횟수, 1~5
}
```

단순한 JVM 프로젝트에서 `useJUnitPlatform()`은 기존의 엔진과 태그 설정을 사용합니다. `useJUnit()`이나 `useTestNG()`에서는 호환되는 Platform 엔진이 있으면 직접 실행할 수 있고, 기본 모드에서 필요한 엔진을 확인할 수 없으면 Gradle을 사용합니다. [프레임워크와 설정별 실행 방식](README.md#how-mutate-runs-your-tests)

기본값은 한 번에 한 변이체입니다. 안정적으로 실패·통과하는 직렬 실행의 테스트 스위트 실행 횟수는 원본 1회, 변이체별 1회, 처음 실패한 변이체마다 `failureRepeats + 2`회를 더한 값입니다. 병렬 실행은 서로 다른 변이체마다 **같은 테스트 전체**를 동시에 실행하므로 고정 포트, 데이터베이스, 파일을 공유하는 테스트는 상태가 섞일 수 있습니다. 테스트가 이를 격리하는 경우 `maxParallelForks`로 동시 변이 실행 수를, `maxConcurrentTestProcesses`로 사용할 테스트 JVM 수의 상한을 설정할 수 있습니다. [병렬 실행](README.md#parallel-runs-opt-in) · [시간 제한](README.md#time-limits)

## 여러 모듈과 통합 점수

루트 `build.gradle.kts`에서 두 플러그인의 버전을 선언하고, 변이 대상으로 삼을 모듈마다 두 플러그인을 적용합니다.

```kotlin
plugins {
    kotlin("jvm") version "2.4.21" apply false
    id("io.github.na2te.mutakt") version "0.2.0" apply false
}
```

기본적으로 각 모듈은 자기 코드의 변이체를 자기 테스트로 판정합니다. `:app`의 테스트로 직접 의존하는 JVM 모듈 `:core`를 판정하려면 `app/build.gradle.kts`에 다음을 추가합니다. 두 모듈 모두 Kotlin/JVM과 mutakt를 적용해야 합니다.

```kotlin
mutakt { targetProject.set(":core") }
```

```sh
./gradlew :app:mutate -Pmutakt=true
./gradlew mutateAggregate -Pmutakt=true
```

첫 명령은 `:core`의 변이체를 `:app`의 테스트로 실행하고 결과를 `app/build/mutakt/report.tsv`에 씁니다. 두 번째 명령은 같은 빌드에서 등록된 태스크들을 실행해 루트의 `build/mutakt/aggregate/report.tsv`에 고유한 변이체별로 한 줄씩 기록합니다. 어떤 태스크의 결과가 쓰였는지는 같은 디렉터리의 `tasks.tsv`에서 확인할 수 있습니다.

같은 변이체를 여러 스위트가 판정했다면 한 곳에서 잡아도 검출로 셉니다. 어느 한 곳에서라도 `CRASHED`나 `UNSTABLE`이면 미확정으로 남깁니다. 테스트 클래스가 없거나 도우미 클래스만 있고 원래 태스크가 테스트 0개를 허용하는 모듈은 다른 모듈의 테스트로 판정할 수 있습니다. 발견된 테스트가 전부 건너뛰어지거나 중단되면 원본 실행은 실패합니다. [대상 모듈 설정](README.md#testing-a-dependency-module) · [통합 보고서](README.md#aggregate-reports)

## Android 로컬 단위 테스트

Android에도 같은 Kotlin 연산자를 적용합니다. AGP 통합은 변이 대상 빌드 변형의 클래스와 리소스를 준비하고 그 변형의 **로컬 JVM 단위 테스트**를 실행합니다. 예를 들어 `mutateDebug`는 `testDebugUnitTest`를 사용합니다.

AGP 9의 내장 Kotlin을 사용하고 루트 빌드에서 Kotlin 버전을 2.4.21로 지정합니다. `settings.gradle.kts`의 플러그인 저장소와 의존성 저장소에 `google()`과 `mavenCentral()`을 모두 둡니다. 다음은 라이브러리 모듈 예제입니다.

```kotlin
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}
plugins {
    id("com.android.library") version "9.4.1"
    id("io.github.na2te.mutakt") version "0.2.0"
}
```

```sh
./gradlew testDebugUnitTest bundleDebugAar
./gradlew mutateDebug bundleDebugAar -Pmutakt=true
```

예제의 `build/mutakt/debug/report.tsv`에는 변이체 네 개 중 두 개가 잡힌 것으로 기록됩니다. 일반 AAR에는 원본 코드가 들어갑니다. Android 모듈 `:app`의 `debug` 변이 ID는 `:app::debug#0`, 루트 Android 모듈에서는 `::debug#0`입니다. JVM 모듈 `:app:debug`의 ID는 `:app:debug#0`입니다. [Android 예제](examples/android/README.md) · [Android 설정과 검증 범위](ANDROID.md)

## 호환성과 알려진 제약

| 항목 | 범위 |
|---|---|
| Kotlin | 컴파일러 플러그인이 요구하는 버전은 **2.4.21**입니다. |
| Kotlin/JVM | `main` 소스가 대상입니다. Gradle 8.3 이상을 지원하며 8.3과 9.8.2에서 검증합니다. |
| Java | Gradle 실행에는 17 이상, 테스트 JVM에는 11 이상이 필요합니다. JUnit 6은 Java 17 이상이 필요하므로 Java 11에서 테스트하려면 JUnit 5를 사용합니다. |
| 테스트 프레임워크 | JUnit 5·6, Kotest 엔진, JUnit 4, TestNG를 지원합니다. |
| Android | 애플리케이션·라이브러리의 호스트 JVM 단위 테스트가 대상입니다. 검증 조합은 AGP 9.2.1 및 9.4.1, Gradle 9.8.2, SDK 36, Kotlin 2.4.21입니다. |

기기·에뮬레이터 계측 테스트와 Kotlin Multiplatform은 향후 지원 범위입니다. `-Pmutakt=true`는 변이 실행 명령에만 주면 됩니다. 전용 컴파일 결과와 런타임은 테스트에 쓰이며 일반 JAR·APK·AAR에는 원래 코드가 들어갑니다.

각 실행은 새 JVM에서 시작합니다. 테스트가 만든 외부 파일, 서비스, 데이터베이스는 테스트 코드에서 정리해야 합니다. 같은 프로젝트를 다른 빌드가 쓰거나 실행 중에 `clean`하면 입력이 바뀔 수 있습니다. 반복 확인은 간헐적 실패를 걸러 주지만 일정한 패턴으로 반복되는 테스트 실패까지 항상 구분할 수는 없습니다. [알려진 제약](README.md#known-limits) · [불안정한 테스트](README.md#flaky-tests) · [문제 해결](README.md#troubleshooting)

컴파일러, 러너, Gradle 플러그인의 역할과 판정 과정을 더 보려면 [한국어 구조 문서](docs/ARCHITECTURE.ko.md)를 참고하세요. 배포된 문서 JAR에는 두 언어의 README와 JVM·Android 예제가 함께 들어 있습니다. [릴리스 노트](RELEASE_NOTES.md) · [Maven Central 문서 JAR](https://repo.maven.apache.org/maven2/io/github/na2te/mutakt-gradle-plugin/0.2.0/mutakt-gradle-plugin-0.2.0-javadoc.jar)
