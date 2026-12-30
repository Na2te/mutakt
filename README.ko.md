# mutakt

[English](README.md) | 한국어

mutakt는 Kotlin 코드를 조금 바꿨을 때 기존 테스트가 그 차이를 잡아내는지 확인합니다. 예를 들어 `age >= 18`을 `age > 18`로 바꾸면 18세에서만 답이 달라집니다. 30세를 확인하는 테스트는 그대로 통과하지만, 18세를 확인하는 테스트는 이 변화를 잡아냅니다. 이렇게 바꾼 코드를 *변이체*라고 합니다.

## 호환 버전

**Kotlin 컴파일러는 패치 버전까지 맞춰야 합니다. Gradle과 Android Gradle Plugin(AGP)은 프로젝트에 맞춰 선택할 수 있습니다.** mutakt가 Kotlin 버전에 맞는 컴파일러 플러그인을 자동으로 선택합니다.

| Kotlin 컴파일러 | mutakt | mutakt 사용 시 최소 Gradle (JVM) |
|---|---|---|
| 2.4.21 | 0.2.1 또는 0.2.2 | 8.3 |
| 2.5.0 | 0.2.2 | 8.14 |

### Kotlin/JVM

[Kotlin Gradle 플러그인](https://kotlinlang.org/docs/gradle-configure-project.html) 2.4.21은 Gradle 7.6.3부터 지원하지만 mutakt가 8.3부터 제공되는 API를 사용합니다. Kotlin 2.5.0에서는 Kotlin 플러그인이 Gradle 8.14 이상을 요구합니다.

AGP는 필요 없습니다. Gradle은 [해당 버전이 지원하는 JDK](https://docs.gradle.org/current/userguide/compatibility.html) 중 17 이상으로 실행하세요. 예를 들어 Gradle 8.3은 JDK 17을 사용하세요. 테스트 JVM은 Java 11 이상, JUnit 6을 쓰면 Java 17 이상이 필요합니다.

**0.2.1**은 Kotlin 2.4.21로 Gradle 8.3과 9.9.4에서 [JVM 예제](examples/jvm/README.md)를 통과했습니다. **0.2.2 로컬 배포 후보**는 아래 36개 조합마다 별도 프로젝트에 설치했습니다. 모든 조합에서 네 변이의 판정이 예상과 일치했고 일반 JAR에 변이 전환 코드가 들어가지 않았습니다.

| Kotlin | 통과한 Gradle 버전 | Gradle 실행 JDK |
|---|---|---|
| 2.4.21 | 8.3, 8.4, 8.5, 8.6, 8.7, 8.8, 8.9, 8.10.2, 8.11.1, 8.12.1, 8.13, 8.14, 8.14.9 | 17 |
| 2.5.0 | 8.14, 8.14.4, 8.14.9 | 17 |
| 2.4.21과 2.5.0 공통 | 9.0.0, 9.1.0, 9.2.1, 9.3.1, 9.4.1, 9.5.0, 9.6.0, 9.7.0, 9.8.1, 9.9.4 | 21 |

최소 버전 바로 아래에서도 확인했습니다. Kotlin 2.4.21과 Gradle 8.2.1에서는 mutakt가 변이 실행을 거부했고, Kotlin 2.5.0과 Gradle 8.13에서는 Kotlin 플러그인이 빌드 구성 단계에서 중단했습니다.

### Android 로컬 단위 테스트

AGP 9의 내장 Kotlin을 사용하세요. **Gradle 9.6.0과 AGP 9.2.1 또는 9.3.1**은 mutakt 0.2.1에서 Kotlin 2.4.21로, 0.2.2 배포 후보에서는 두 Kotlin 버전 모두로 통과했습니다. 이 조합은 Kotlin 2.5.0으로 옮길 때도 Gradle과 AGP를 그대로 쓸 수 있습니다.

먼저 [AGP 계열별 최소 Gradle](https://developer.android.com/build/releases/about-agp#updating-gradle)을 확인하세요. 마지막 열에 적힌 Gradle과 AGP 조합 18개를 0.2.2 로컬 배포 후보로 두 Kotlin 버전에서 각각 실행했습니다. 총 36개 조합 모두 [개별 변이 실행과 전체 변이 판정](ANDROID.md#compatibility-verification)을 통과했고 일반 AAR에 변이 전환 코드가 들어가지 않았습니다.

| 테스트한 AGP | 최소 Gradle | 0.2.1 (Kotlin 2.4.21) | 0.2.2 배포 후보 (두 Kotlin 버전 공통) |
|---|---|---|---|
| 9.0.1 | 9.1.0 | 9.9.4 | 9.1.0, 9.9.4 |
| 9.1.1 | 9.3.1 | 9.9.4 | 9.3.1, 9.9.4 |
| 9.2.1 | 9.4.1 | 9.6.0, 9.9.4 | 9.4.1, 9.6.0, 9.9.4 |
| 9.3.1 | 9.5.0 | 9.6.0 | 9.5.0, 9.6.0, 9.7.0, 9.9.4 |
| 9.3.3 | 9.5.0 | 9.9.4 | 9.5.0, 9.9.4 |
| 9.4.1 | 9.6.0 | 9.9.4 | 9.6.0, 9.8.1, 9.9.4 |
| 9.5.3 | 9.6.0 | 9.9.4 | 9.6.0, 9.9.4 |

- AGP 8.13.2와 Gradle 8.14.9에서는 mutakt가 변이 실행을 거부했습니다. Android에서는 AGP 9의 내장 Kotlin이 필요합니다.
- AGP 9.5.3은 Gradle 9.3.1에서 빌드를 중단했습니다. 이 경우 Kotlin은 유지하고 Gradle을 9.6.0 이상으로 올리세요.

[Kotlin 공식 지원 표](https://kotlinlang.org/docs/gradle-configure-project.html)에서 완전 지원하는 상한은 Kotlin 2.4.21의 경우 Gradle 9.7.0과 AGP 9.3.1, Kotlin 2.5.0의 경우 Gradle 9.8.1과 AGP 9.4.1입니다. 상한을 넘는 버전은 위 표에 있는 조합에서만 동작을 확인했습니다.

## 빠른 시작

다음 예제는 **mutakt 0.2.2**와 **Kotlin 2.4.21** 기준입니다. Gradle 8.14 이상에서는 Kotlin만 2.5.0으로 바꿔도 됩니다. 0.2.2가 Maven Central에 올라오기 전에는 [로컬 빌드](RELEASING.md#local-candidate-verification)를 사용하거나 mutakt 0.2.1과 Kotlin 2.4.21을 조합하세요.

**1.** `settings.gradle.kts`의 플러그인 저장소와 의존성 저장소에 Maven Central을 추가하세요. 의존성 저장소를 모듈 빌드 파일에서 관리한다면 두 번째 `mavenCentral()`은 그곳에 넣으세요.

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

**2.** 모듈의 `build.gradle.kts`에 `io.github.na2te.mutakt` 플러그인을 추가하세요. 프로젝트의 테스트 설정은 그대로 쓸 수 있습니다. JUnit Jupiter를 쓰는 모듈의 전체 예제입니다.

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt") version "0.2.2"
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
```

**3.** 평소처럼 테스트를 실행한 뒤, 같은 테스트로 변이체를 검사하세요. Windows에서는 `.\gradlew.bat`를 쓰면 됩니다. `-Pmutakt=true`는 변이 테스트를 실행할 때만 붙이세요. [실행 가능한 JVM 예제](examples/jvm/README.md)

```sh
./gradlew test
./gradlew mutate -Pmutakt=true
```

## 결과 읽기

콘솔에 표시된 `survived`부터 확인하세요. 예제의 `isAdult(age)`는 `age >= 18`을 반환하고, 테스트는 30세만 확인합니다.

```text
mutakt: 4 mutants, 2 survived, score 50%
  survived  src/main/kotlin/Age.kt:1:29  ConditionalBoundary
  survived  src/main/kotlin/Age.kt:1:25  TrueReturn
```

예제의 `AgeTest.kt`에 `org.junit.jupiter.api.Assertions.assertFalse`를 import하세요. `assertTrue(isAdult(18))`을 추가하면 `>=`를 `>`로 바꾼 `ConditionalBoundary`를 잡습니다. `assertFalse(isAdult(17))`을 추가하면 항상 참을 반환하는 `TrueReturn`도 잡습니다. `mutate`를 다시 실행하면 점수가 **50%(2/4)에서 100%(4/4)**로 올라갑니다. 어떤 입력을 넣어도 원본과 동작이 같은 변이체도 있으니, 테스트를 추가하기 전에 실제로 달라지는 동작을 찾으세요.

| 판정 | 뜻 |
|---|---|
| `KILLED` | 원본은 통과했고, 변이체에서는 같은 테스트 실패가 반복됐습니다. |
| `SURVIVED` | 변이체를 켜도 실패한 테스트가 없었습니다. |
| `TIMED_OUT` | 원본과 비교해 변이체가 반복해서 제한 시간을 넘겼습니다. 점수에서는 검출로 셉니다. |
| `CRASHED` | 테스트 실행이 판정에 쓸 결과를 남기지 못했습니다. 보고서에 표시된 로그를 확인하세요. |
| `UNSTABLE` | 반복 실행 결과가 엇갈렸습니다. 실패한 테스트가 상태를 공유하거나 간헐적으로 실패하는지 확인하세요. |

점수는 전체 변이체 중 `KILLED`와 `TIMED_OUT`의 비율이며 소수점 이하는 버립니다. 모듈의 `build/mutakt/report.tsv`에는 변이체 ID, 소스 위치, 판정이 있고, `failures.tsv`에는 실패한 테스트가 기록됩니다. 미확정 판정이 하나라도 있으면 전체 점수는 `score unavailable`로 표시됩니다. 이유는 `run-metadata.tsv`의 `score_unavailable_reason`에서 확인하세요. 테스트가 없어 모듈 판정을 건너뛴 경우에는 `not-judged.txt`에 사유가 남습니다.

### 변이체 하나만 다시 실행하기

`report.tsv`에서 ID를 복사해 같은 테스트 태스크를 실행하세요. JVM 예제에서 18세 경계값을 바꾼 변이체의 ID는 `:#1`입니다.

```sh
MUTAKT_MUTANT=':#1' ./gradlew test --rerun -Pmutakt=true
```

PowerShell에서는 실행 후 환경 변수를 지워야 다음 테스트가 원본으로 돌아갑니다.

```powershell
$env:MUTAKT_MUTANT = ':#1'
.\gradlew.bat test --rerun -Pmutakt=true
Remove-Item Env:MUTAKT_MUTANT
```

## 여러 모듈과 Android

| 검사하려는 대상 | 실행 방법 |
|---|---|
| JVM 모듈 하나 | 해당 모듈에 플러그인을 적용하고 `./gradlew :app:mutate -Pmutakt=true`를 실행하세요. |
| 다른 모듈의 테스트가 검증하는 코드 | 두 모듈 모두 Kotlin/JVM과 mutakt를 적용하세요. `:app`의 테스트가 `:core`에 직접 의존한다면 `app/build.gradle.kts`에 `mutakt { targetProject.set(":core") }`를 추가하고 `./gradlew :app:mutate -Pmutakt=true`를 실행하세요. 결과는 `app/build/mutakt/`에 있습니다. |
| 전체 모듈 | `./gradlew mutateAggregate -Pmutakt=true`를 실행하세요. 루트의 `build/mutakt/aggregate/report.tsv`에 같은 변이체가 한 번씩만 기록됩니다. |
| Android 빌드 변형 | AGP 9의 내장 Kotlin 버전을 2.4.21 또는 2.5.0으로 지정하고, 두 저장소 블록에 `google()`과 `mavenCentral()`을 두세요. `./gradlew :app:mutateDebug -Pmutakt=true`는 `testDebugUnitTest`를 실행합니다. 결과는 `app/build/mutakt/debug/report.tsv`에 있습니다. [Android 예제](examples/android/README.md) |

## 지원 범위와 알려진 제약

- Kotlin/JVM의 `main` 소스와 Android 앱·라이브러리의 로컬 JVM 단위 테스트를 지원합니다. Kotlin Multiplatform과 기기·에뮬레이터 계측 테스트는 지원 대상에서 제외됩니다. [Android 검증 범위와 재현 방법](ANDROID.md#compatibility-verification)
- JUnit 5·6, Kotest, JUnit 4, TestNG를 쓸 수 있습니다. 테스트 JVM에는 Java 11 이상이 필요하고, JUnit 6은 Java 17 이상이 필요합니다. 기본값 `auto`는 테스트 태스크 설정에 따라 Gradle을 사용합니다. 항상 프로젝트의 테스트 태스크를 쓰려면 `mutakt { testExecution.set("gradle") }`를 설정하세요.
- `mutate` 실행 중에는 같은 프로젝트에서 다른 빌드나 `clean`을 실행하지 마세요. 테스트가 읽는 파일이 바뀌면 결과에 영향을 줄 수 있습니다. 테스트에서 만든 데이터베이스나 컨테이너도 테스트가 직접 정리해야 합니다.

### 어떤 코드를 바꾸나

비교식(`>=` → `>`), 동등성 비교, 논리식, 산술식, 반환값을 바꾸거나 `Unit`을 반환하는 호출을 제거합니다. 함수 하나를 제외하려면 `@Suppress("mutakt")`, 파일 전체를 제외하려면 `@file:Suppress("mutakt")`를 붙이세요. 빠진 코드와 이유는 소스 모듈의 `build/mutakt/catalog/scope.tsv`에서 볼 수 있습니다. Android에서는 해당 빌드 변형 폴더 아래에 있습니다.

`smart_cast_skipped`는 조건이나 호출을 바꿀 때 Kotlin의 스마트 캐스트에 영향을 줄 수 있어 제외한 위치입니다. 소스를 직접 바꾸면 컴파일되더라도 다른 오버로드가 호출될 수 있습니다. Mutakt는 이를 보수적으로 판단하므로, 같은 값을 다른 곳에서 스마트 캐스트했다면 안전하게 바꿀 수 있는 비교도 빠질 수 있습니다. 제외된 위치는 실행하지 않고 점수의 분모에서도 뺍니다.

예를 들어 `while (name != null && seen.add(name)) { if (name == "root") break }`에서는 `seen.add(name)`에 널 검사가 필요하므로 `name != null`과 `&&`를 유지합니다. 이처럼 `if`나 `while`이 널 검사로 시작하고 같은 `String?` 지역 변수의 값이 바뀌지 않았다면, 본문 바로 안쪽의 `if`에서 문자열 리터럴과 비교하는 `name == "root"`는 뒤집을 수 있습니다.

### 병렬 실행

기본값은 한 번에 변이체 하나입니다. `mutakt { maxParallelForks.set(2) }`로 설정하면 같은 테스트가 두 곳에서 동시에 실행될 수 있습니다. 각 실행에 별도 파일, 포트, 데이터베이스를 할당할 수 있을 때 사용하세요.

## 문제 해결

| 증상 | 확인할 것 |
|---|---|
| `tests fail without any mutant` | `build/tmp/mutate/baseline.log`를 여세요. Android의 debug는 `build/tmp/mutateDebug/baseline.log`입니다. 일반 테스트 태스크에서 적어도 한 테스트가 통과하는지 확인하세요. Gradle의 사용자 정의 훅이 필요하면 `testExecution.set("gradle")`를 사용하세요. |
| `KILLED` 판정이 의심됨 | `report.tsv`의 ID로 해당 변이체만 다시 실행해 이전 테스트 데이터가 남았는지 확인하세요. 간헐적 실패가 의심되면 `mutakt { failureRepeats.set(3) }`로 확인 횟수를 늘릴 수 있습니다(기본 2회, 범위 1~5회). |
| `the test JVM ended without reporting results` | 보고서에 표시된 종료 로그를 여세요. 원본 테스트에서 힙 부족이 확인되면 테스트 JVM의 힙을 늘리세요. Kotlin/JVM의 예는 `tasks.test { maxHeapSize = "2g" }`입니다. |
| `mutate`에서만 `@Timeout`이나 `withTimeout` 실패 | 변이 테스트에서는 원본 실행도 더 오래 걸릴 수 있습니다. 해당 테스트의 제한 시간을 조정하거나, 변이 실행에서만 태그로 제외하세요. |
| ArchUnit이 `dev.mutakt.runtime.MutantSwitch`를 거부함 | 아키텍처 규칙에서 `dev.mutakt.runtime..` 패키지를 허용하거나 변이 실행에서만 해당 테스트의 태그를 제외하세요. |
| Windows에서 `FileNotFoundException` 경로에 `?`가 보임 | 현재 Windows 코드 페이지로 표현할 수 있는 경로로 프로젝트를 옮기세요. |
| `compileTestKotlin`에서 `Cannot access ... it is internal` 오류 | 빌드 경로에 쉼표가 있다면 `layout.buildDirectory`를 쉼표 없는 경로로 지정하세요. |
