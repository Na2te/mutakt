# 변이 판정과 배포 산출물 정확성 점검

2026년 11월 23일, `main`의 `7b06d95`를 기준으로 현재 지원하는 Kotlin/JVM 코드의 변이 생성, 런타임 ID 선택, 러너 입력, Gradle 점수 집계와 문서 JAR를 확인했다. 아래 여섯 항목은 수정 전 동작을 재현했다.

| 번호 | 결함 | 수정 및 재발 검증 |
|---|---|---|
| 1 | `if (x > 0 && x <= 0)`에서 정수 `x`가 변하지 않아도 본문 변이가 `SURVIVED`로 분모에 포함됐다. | 원본 분기의 비교에서 가능한 값을 추적한다. 단독 활성화로 도달할 수 없는 본문 변이를 `eliminated`로 기록하고 JVM 메서드의 변이 예산에서 제외한다. 바깥 연산자가 본문을 열면 원래 코드가 실행된다. |
| 2 | 런타임에 `:app#+3` 또는 `:app#03`을 주면 실제 `:app#3`이 켜졌다. `:app#-1`도 모듈에 활성 변이가 있다고 표시했다. | 마지막 `#` 뒤의 순번이 컴파일러가 출력하는 십진 표기와 일치할 때만 활성화한다. `#0`, 모듈 이름 안의 `#`, 최대 순번과 잘못된 선택자를 대조한다. |
| 3 | 컴파일러와 러너의 카탈로그 판독기는 머리글이 없는 두 행에서 첫 변이를 버리고 둘째만 반환했다. Gradle은 한 행짜리 파일을 빈 카탈로그로 셀 수 있었다. | 머리글, 5개 필드, 고유한 정규 ID, 연산자, 파일, 양의 줄·열 번호를 검사한다. Gradle은 테스트가 없는 경로에서도 읽기에 실패한 카탈로그를 거부한다. 머리글만 있는 빈 카탈로그와 `+1`·`01`로 기록된 양의 소스 좌표는 읽을 수 있다. |
| 4 | 보고서가 카탈로그와 같은 ID를 다른 소스 위치에 붙여도 모듈 점수가 나왔다. 콘솔 요약은 판정 열만으로 점수를 다시 계산했고, 짧은 행을 만나면 인덱스 오류가 날 수 있었다. | 콘솔 요약과 실행 메타데이터가 같은 판정 함수를 쓴다. 각 ID에서 연산자·파일·줄·열이 일치해야 점수를 낸다. 누락, 중복, 잘못된 위치와 알 수 없는 판정은 테스트로 고정했다. |
| 5 | 전체 보고서를 먼저 합치면서 한 태스크의 중복 행을 두 스위트의 판정처럼 처리했다. 다른 태스크의 카탈로그에만 있는 ID도 점수로 인정했다. | 태스크마다 자기 카탈로그와 대조한 뒤 스위트 간 결과를 병합한다. 충돌한 태스크와 ID를 알리고 집계를 중단한다. 두 스위트가 동일한 소스 지점을 정상 판정하면 여전히 하나로 센다. |
| 6 | 문서 JAR를 만들 때 `docs/` 전체를 복사해 미추적 점검 문서 4개까지 로컬 배포 산출물에 들어갔다. | 공개할 문서·예제·키 파일 15개를 `release-files.txt`로 지정했다. 배포 검증기는 빠진 파일과 목록 밖의 파일을 검사한다. |

## 같은 소비 프로젝트에서 관측한 점수

입력은 `Int.MIN_VALUE`, `-1`, `0`, `1`, `7`, `Int.MAX_VALUE`였다. 모든 입력에서 원본은 `"off"`를 반환한다. `:#4`는 `&&`를 `||`로 바꿔 본문을 열 수 있다. `:#5`는 그 본문의 `x == 7`만 뒤집기 때문에 혼자서는 본문에 진입할 수 없다.

| 실제 Gradle 결과 | `7b06d95` | 수정 후 |
|---|---:|---:|
| 카탈로그 ID 수 | 6 | 5 |
| `KILLED` / `SURVIVED` | 4 / 2 | 4 / 1 |
| 모듈 요약·메타데이터·전체 점수 | 66% | 80% |

수정 후 `scope.tsv`에는 `:#5`, `NegateEquality`, 소스 5행 20열이 `eliminated`로 남았다. 오른쪽 비교의 `:#3`은 실제 평가되며 `<=`를 `<`로 바꿔도 이 조건에서 결과가 같으므로 `SURVIVED`로 남았다. 회귀 테스트는 이 분모와 함께 getter 재호출, 변경 가능한 변수, 정수 양 끝, `NaN`, 부호가 다른 0, 무한대, 호출 횟수와 예외를 확인한다. [컴파일러 회귀 테스트](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ReachabilityTest.kt) · [Gradle 점수 회귀 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/RunMetadataTest.kt)

## 추가 재현 결과 — 두 불변 값의 비교

첫 수정이 병합된 `aaae826`에서도 `if (x < y && x >= y)`의 본문을 변이하면 그 ID가 분모에 남았다. 두 `Int` 매개변수는 바뀌지 않는다. 오른쪽 비교가 실행되는 순간에는 이미 `x < y`이므로 본문에는 진입할 수 없다. 같은 누락이 `if (x < y) return` 다음에 `if (y > x)`를 쓴 코드에서도 재현됐다.

| 재현한 결함 | 수정 | 회귀 검사 |
|---|---|---|
| 두 값의 상대 순서를 잊어 모순된 조건의 본문에 변이를 남겼다. | 분기별로 가능한 대소·동등 관계를 추적한다. 피연산자를 바꿔 쓰거나, `val` 별칭 또는 세 번째 값으로 앞뒤 비교를 이어도 관계를 보존한다. | `Int`와 `Double`의 비교 연산자 6개, 논리 연산자 2개, 피연산자 순서를 조합한 조건 288가지에서 두 본문을 일반 Kotlin 실행과 대조한다. `NaN`, 부호가 다른 0, 무한대와 정수 양 끝을 포함한다. |
| 앞의 분기가 반환하거나 예외를 던져도 다음 문장에 그 경로를 포함했다. | 같은 블록에서 다음 문장까지 도달하는 경로의 조건만 합친다. | `return`, `throw`, `continue`, `break`를 확인한다. 예외를 잡은 뒤, 루프 밖, `return@run` 뒤 순서대로 실행되는 본문의 변이도 확인한다. |

Kotlin 2.4.21의 IR에서 `Byte`·`Short`의 대소 비교는 `toInt()`를 거치고, `Char`는 `compareTo`의 결과를 0과 비교한다. 해당 기본형의 값과 순서를 보존하는 경우를 추적한다. `Int.toByte()`로 값이 달라지는 예, 사용자 정의 `compareTo`, `Double.compareTo`가 두 부호의 0을 구별하는 예에서는 실제로 실행되는 본문과 변이를 유지한다.

각 ID를 따로 켜는 Gradle 회귀 테스트에는 두 값 각각에 위의 입력 6개를 넣어 36쌍을 실행한다. `:#5`는 단독으로 본문을 열 수 없으므로 제외되고, `:#4`가 바깥 논리 연산자를 바꾸면 원래 본문이 실행된다. `:#3`은 평가되는 오른쪽의 `>=`를 `>`로 바꾸므로 두 조건 모두 거짓이 되어 `SURVIVED`로 남는다. 별도 테스트에서는 모순된 본문을 130개 넣어 메서드의 마지막 비교가 변이 예산 안에 드는지도 확인한다. [컴파일러 회귀 테스트](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ComparisonReachabilityTest.kt) · [모듈·통합 점수 회귀 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/RunMetadataTest.kt)

동일한 소스와 테스트를 두 소비 프로젝트에 복사하고 로컬 Maven 저장소에서 각각 설치해 `mutateAggregate`를 실행했다. 각 실행에서 모듈과 통합 보고서의 행이 일치했다.

| 설치한 로컬 버전 | 카탈로그 | `KILLED` | `SURVIVED` | 모듈·통합 점수 |
|---|---:|---:|---|---:|
| 이전 `0.0.0-audit.20261123.2` | 6 | 4 | `:#3`, `:#5` | 66% |
| 수정 후 `0.0.0-audit.20261123.4` | 5 | 4 | `:#3` | 80% |

수정 후 `scope.tsv`는 `Ordering.kt` 5행 20열의 `:#5 NegateEquality`를 `eliminated`로 기록했다. 두 실행의 통합 보고서 모두 미판정·미해결·건너뛴 태스크 수가 0이었다.

구현 커밋 `e2f1045`에서 컴파일러 테스트 112개와 런타임 테스트 6개가 통과했다. 러너 테스트는 162개 통과, 11개 건너뜀, 실패 0개였다. Gradle 플러그인에서는 점수·메타데이터 20개, 통합 보고서 2개, 컴파일 연동 6개, 설치 검증 2개, Android 4개로 총 34개가 모두 통과했다. 커밋에 들어 있는 파일만으로 다시 만든 네 모듈의 바이너리 JAR는 소비 프로젝트에 설치한 JAR와 SHA-256이 각각 일치했다.

GitHub Actions는 계정 결제 또는 사용 한도로 실행기를 배정받지 못했다. 위 수치는 Windows에서 실행한 결과다. [PR #239](https://github.com/Na2te/mutakt/pull/239)

컴파일러 회귀 및 점수 재현은 저장소 루트에서 다음 두 명령으로 반복할 수 있다.

```powershell
.\gradlew.bat :compiler-plugin:test --tests '*ComparisonReachabilityTest'
.\gradlew.bat :gradle-plugin:test --tests '*RunMetadataTest.an unreachable body*'
```

분석은 원본 실행에서 증명할 수 있는 조건에 한정된다. 호출할 때마다 값이 달라질 수 있는 getter나 사용자 비교 함수는 직접 실행되는 경로를 보존한다. 임의의 함수가 항상 같은 값을 돌려준다는 사실이나 모든 프로그램에서 동치인 변이를 일반적으로 판별하는 데에는 한계가 있다.

## 손상된 보고서 재현

같은 Gradle 태스크에 입력 파일만 바꿔 넣었다. 정상 대조군은 두 스위트가 같은 지점을 각각 `KILLED`와 `SURVIVED`로 판정한 경우다.

| 입력 | 수정 전 | 수정 후 |
|---|---|---|
| 카탈로그는 `A.kt`, 같은 ID의 결과는 `B.kt` | `KILLED`면 모듈 요약 100%, `SURVIVED`면 잘못된 파일을 생존 위치로 표시 | `score unavailable`과 소스 지점 불일치 사유를 표시하고 위치 출력을 생략 |
| A의 보고서가 B의 카탈로그에만 있는 ID를 판정 | 전체 100% | A의 카탈로그에 없는 ID라는 오류 |
| A의 보고서에 같은 ID의 `KILLED`와 `SURVIVED`가 함께 있음 | 전체 100% | A의 중복 행 오류 |
| 두 스위트가 각자 같은 소스 지점을 정상 판정 | 1개, 전체 100% | 1개, 전체 100% |

카탈로그를 읽고 런타임 상태를 직접 조회하는 테스트도 같은 입력을 모듈별로 대조한다. [집계 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/MutationReportAggregationTest.kt) · [컴파일러 판독 테스트](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/MutantCatalogTest.kt) · [러너 판독 테스트](../runner/src/test/kotlin/dev/mutakt/runner/MutantCatalogTest.kt) · [런타임 선택 테스트](../runtime/src/test/java/dev/mutakt/runtime/MutantSwitchTest.java)

## 검증 범위

도달성 판정은 원본 IR, 불변 값의 기본형 비교와 분기 순서에 근거한다. 값 범위를 알 수 없는 호출과 변경 가능한 값을 만나면 실행될 가능성을 남겨 둔다. 이때 카탈로그에는 입력에 따라 결과를 바꾸지 않는 동치 변이가 남을 수 있다.

러너의 실패 재현과 결과 파일 게시도 확인했다. 반복 실행에서 실패한 테스트가 달라지면 `UNSTABLE`로 남는다. 제한 시간에 완성된 결과 파일이 있으면 그 판정을 읽고, `.part`만 남거나 실패 기록이 잘렸으면 결과를 무효로 처리한다. 이 사례들은 기존 러너 회귀 테스트를 통과했다. [실패 재현 테스트](../runner/src/test/kotlin/dev/mutakt/runner/VerdictVerificationTest.kt) · [결과 파일과 제한 시간 테스트](../runner/src/test/kotlin/dev/mutakt/runner/ForkedTestsTest.kt)

구현 커밋 `37151d2`로 로컬 Maven 저장소에 서명 없는 `0.0.0-audit.20261123.2`를 만들었다.

- 네 모듈과 Gradle 플러그인 마커의 산출물 검증을 통과했다. `docs/`, `examples/`, `keys/`에 미등록 파일을 둔 빌드에서도 문서 JAR는 공개 파일 목록과 일치했다. 별도 사본의 JAR에 미등록 문서를 직접 넣고 체크섬을 갱신하자 검증기가 그 파일을 지목해 실패했다. [공개 파일 목록](../release-files.txt) · [배포 검증기](../scripts/verify-release.mjs)
- 이 버전을 새 JVM 예제 프로젝트에 설치해 일반 테스트와 변이 테스트를 실행했다. 보고서에는 `KILLED` 2개와 `SURVIVED` 2개가 있었고, 예제의 일반 JAR에는 변이 게이트가 없었다. [설치 검증 절차](../RELEASING.md) · [설치 결과 검사](../scripts/release-smoke.mjs)
- 런타임 JAR를 뺀 독립 러너에 머리글이 없는 카탈로그를 건넸다. 러너는 파일 경로와 기대한 머리글을 출력하고 종료 코드 1을 반환했다. Gradle 플러그인의 집계·메타데이터 회귀 테스트 11개를 별도로 실행해 모두 통과했다. 여기에는 소비 프로젝트에서 분모를 확인하는 경우와 손상된 보고서가 가리키는 파일을 콘솔에서 숨기는 경우가 포함된다.

### 첫 여섯 결함 수정 후의 Windows 전체 빌드

2026년 11월 23일, Android 테스트를 켠 `build`가 5시간 3분 19초 만에 성공했다. Gradle 플러그인 테스트 281개는 이 빌드에서 실행했고, 나머지 세 모듈에서는 재부팅 후 통과한 실행 결과를 Gradle이 재사용했다. 네 모듈의 JUnit XML을 합산한 결과는 다음과 같다.

| 모듈 | 발견 | 통과 | 건너뜀 | 실패·오류 |
|---|---:|---:|---:|---:|
| 컴파일러 플러그인 | 107 | 107 | 0 | 0 |
| 런타임 | 6 | 6 | 0 | 0 |
| 러너 | 173 | 162 | 11 | 0 |
| Gradle 플러그인 | 281 | 281 | 0 | 0 |
| **합계** | **567** | **556** | **11** | **0** |

러너에서 건너뛴 11개 중 9개는 자식 JVM에서 지정된 시스템 속성으로 실행하는 테스트용 클래스다. 나머지 2개는 Linux의 분리된 자식 프로세스 정리와 Linux·macOS의 파일 권한을 검사한다. 통과 항목에는 Android 통합 테스트 4개, Gradle 8.3·9.8.2 호환성 검사, 판정을 확정할 수 없는 실행에서 점수를 숨기는 검사도 포함된다. [Android 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/AndroidMutationTest.kt) · [점수 표시 회귀 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/VerdictReliabilityTest.kt)

### 다시 실행하기

이 Windows 환경에서는 `ANDROID_HOME`에 Android SDK를, `JAVA_HOME_17_X64`와 `JAVA_HOME_11_X64`에 호환성 테스트용 JDK를 지정했다. 저장소 루트에서 다음 명령으로 전체 테스트와 로컬 배포 검증을 반복할 수 있다.

```powershell
.\gradlew.bat build -PandroidTests=true '-Dorg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64'
node --test scripts/example-report.test.mjs
.\gradlew.bat releaseBundle '-PreleaseVersion=0.0.0-audit.20261123.2' -PunsignedRelease=true
node scripts/verify-release.mjs build/release-repository 0.0.0-audit.20261123.2 --unsigned
```

저장소 CI도 기본 빌드에서 회귀 테스트를 실행하고, 로컬 Maven 저장소로부터 예제를 설치해 보고서와 일반 JAR를 확인한다. [CI 설정](../.github/workflows/ci.yml)

## `55c0f0d`에서 추가로 재현한 Kotlin/JVM 결함

Kotlin 2.4.21에서 같은 소스를 일반 빌드와 계측 빌드로 컴파일했다. 변이를 모두 끈 실행, 무관한 ID를 켠 실행, 목표 ID 하나를 켠 실행을 대조했다. Opus는 별도 작업 디렉터리에서 기준 커밋의 플러그인으로 아래 코루틴, 혼합 enum, 메서드 크기 및 바이트코드 복원 문제를 재현했다.

| 결함 | 수정 전 관측 | 회귀 기준 |
|---|---|---|
| 코루틴 반환 | `suspend fun f(xs: List<Int>): Int = leaf(xs)`에서 변이를 꺼도 호출자의 continuation과 박싱된 객체가 바뀌었다. 일반 빌드가 전달하는 null을 계측 빌드는 언박싱하다 NPE로 처리했다. 지연 재개에서도 발생했다. | 비활성 경로는 Kotlin의 원래 반환을 실행한다. 선택된 반환만 피연산자를 평가한 뒤 값을 대체한다. 즉시·지연 완료, 예외·취소 경로, 지역 함수, 익명 클래스 이름, 루프 탈출, 다른 반환 ID를 대조한다. [코루틴 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/SuspendReturnAbiTest.kt) |
| 혼합 enum 분기 본문 복제 | 같은 JVM 이름의 지역·익명 클래스가 서로 덮어써서, 원본에서 실행되는 비교 ID 네 개가 `eliminated`에 들어갔다. 직렬화 가능한 람다의 클래스 이름도 달라졌다. | 조건은 Kotlin의 원래 enum·null 평가 순서를 보존하고, 선택된 분기의 본문을 한 번만 생성한다. 클래스 및 indy 람다 모드에서 실제 키와 본문 ID를 각각 켠다. [혼합 enum 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/MixedEnumResultTest.kt) |
| 큰 문자열 `when` | 소스에 쓴 `||`와 반복 키가 함께 있으면 키마다 다른 키의 검사까지 복제했다. Opus의 80키 메서드는 341바이트에서 46,741바이트로 커졌고, 120키에서는 JVM 한도를 넘어 함수의 변이가 사라졌다. | 원래 switch에서 얻은 첫 일치 위치로 각 키를 비교해 키 수에 비례하는 코드를 낸다. 120키에서 실제 switch와 키·논리 연산자의 동작을 검사한다. [큰 switch 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/LiteralWhenTest.kt) |
| 큰 메서드의 원본 복원 | 원본이 참조한 합성 메서드 `f$lambda$1`가 계측본에서는 다른 람다였다. 두 번째 호출 결과가 `second`에서 `first`로 바뀌었다. 변이를 모두 꺼도 발생했다. | 복원 본문이 사용하는 생성 멤버의 신원을 확인한다. 안전한 복원은 원본처럼 실행되고, 호환되지 않는 복원은 진단과 함께 실패해야 한다. [복원 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/OversizedFallbackReferencesTest.kt) |
| 도달할 수 없는 본문의 점수 | `Nothing`을 반환하는 호출, `try/finally` 안의 반환, `while` 또는 `do/while`의 반환으로 경로가 끝나도 뒤의 본문 변이가 남았다. | 정상 종료·예외 처리와 각 루프의 `break`·`continue` 목적지를 구별한다. 참으로 실행되는 대조군을 유지하고, 앞 조건을 뒤집으면 뒤 본문의 원식이 실행돼야 한다. [컴파일러 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/CompletionReachabilityTest.kt) · [점수 회귀](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/RunMetadataTest.kt) |
| 큰 함수 안의 별도 JVM 메서드 | 바깥 함수가 크기 상한으로 전부 생략되면 안의 비인라인 람다, 지역 함수와 클래스까지 카탈로그에서 사라졌다. | 별도 메서드에서 실제로 동작하는 변이를 확인한다. 인라인 확장으로 바깥 메서드에 들어가는 지점에는 그 메서드의 한도가 적용된다. [크기 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/SkippedMethodNestedCodeTest.kt) |
| 접힌 상수 반환의 동치 변이 | `1 - 1`에 `ZeroReturn`, `1 < 2`에 `TrueReturn`이 붙어 점수 분모에 남았다. | Kotlin이 접은 값과 대체 상수가 같을 때 해당 반환 변이를 생략한다. 식 내부의 산술 변이, 부작용이 있는 호출과 부호가 다른 0은 각각 검사한다. [상수 반환 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/FoldedReturnTest.kt) |
| 카탈로그의 소스 경로 | 탭·CR·LF가 든 경로를 기록하면 읽을 때 행이나 열이 갈라졌다. | 실제 제어 문자가 든 위치에는 컴파일 진단을 내고 깨진 카탈로그를 게시하기 전에 멈춘다. 공백·한글·일반 역슬래시는 그대로 왕복한다. Windows에서는 경로 문자열의 쓰기·읽기 경계를 시험했다. [경로 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/MutantCatalogPathTest.kt) |

### 추가 회귀 사례의 실행 결과

- `if (x < y) absorb(noResult())`에서는 `Nothing`을 돌려주는 인자 때문에 호출이 끝나지 않는다. 뒤의 같은 조건 안에 있던 `audit#5`가 제거됐다. `finally`의 반환이 앞선 `break`를 취소하는 예제에서는 `audit#10`이 제거됐다. 조건을 바꿔 실제로 루프 밖에 나가는 대조군의 `audit#15`는 남았다. 소비 프로젝트에서도 `Nothing` 가드의 모듈·집계 보고서가 모두 4개 중 4개 검출, 100%였다.
- 같은 `halt(): Nothing`을 지역 변수 대입, 문자열 템플릿과 가변 인자에서 호출하면 뒤따르는 비교가 단독으로 실행될 수 없다. `scope.tsv`에서 각 비교의 `audit#4`, `#15`, `#22`가 `eliminated`가 됐다. 필드 대입 `#9`도 제거 상태를 유지했다. 별도 예제의 `if (x < y) { if (halt()) … }`와 `if (x < y && halt()) …` 뒤에서는 `#5`와 `#12`가 제거됐고, 앞 조건을 `x > y`로 바꾼 함수에서는 `#19`가 남았다. 각 가드의 비교를 바꾸면 뒤 본문에서 원래 값을 얻는다. `lazy`의 람다와 정상 종료할 수 있는 인자는 양성 대조군으로 확인했다.
- 대입 사례만 담은 별도 Gradle 프로젝트에서 같은 테스트를 두 버전으로 실행했다. 첫 조건 `if (x < y) result = halt()` 뒤에 `if (x < y) return if (x == 7) "seven" else "other"`를 뒀다. 입력 `(7, 7)`과 `(7, 1)`은 `"ok"`를 반환하고 `(7, 8)`은 예외를 던진다. 버전 `.5`의 모듈·집계 점수는 모두 4/5(80%)였고 `:#4`가 생존했다. `.7`에서는 같은 테스트가 4/4(100%)였으며 `scope.tsv`에 `:#4 NegateEquality`의 제거 위치가 6행 27열로 남았다. 두 집계 모두 미판정·미해결·건너뛴 태스크는 0개였다.
- 코루틴 반환식을 복제한 중간 구현에서는 같은 함수 뒤에 있는 람다의 JVM 번호가 밀렸다. 번호만 보존해도 활성 변이에서 피연산자가 기록하는 직렬화 가능 람다 이름은 달라졌다. 최종 사례에서 일반 반환값은 9, 선택된 반환값은 0이고 두 실행이 기록한 클래스 이름은 모두 `ProbeKt$inspect$2`였다. 큰 메서드 복원 사례의 일반·비활성·무관 ID 결과는 모두 `Success(4)`였다.
- enum 조건의 람다·지역 선언은 한 번만 생성해야 한다. 또, `@JvmField` 키와 중첩된 정수 switch가 있는 예제에서 일반 빌드는 예상 밖의 null에 NPE를 냈는데, 중간 구현은 11을 반환했다. 해당 조건을 원래 형태로 유지하고 생략한 비교의 줄·열·이유를 `dispatch_skipped`에 기록한다. 이 기록은 Gradle 메타데이터와 요약에서도 확인할 수 있다.
- Opus가 재실행한 혼합 enum에서 지역·익명 클래스 안의 두 ID가 각각 `pos`, `neg`를 냈다. 큰 메서드가 복원된 별도 예제에서는 기본값 2가 람다의 두 비교 ID에서 각각 1과 3이 됐다. 복원한 메서드에서 호출하는 람다도 독립적으로 변이할 수 있다. 40·80·120키 문자열 switch의 최종 코드 크기는 각각 3,971·8,092·12,212바이트였다.

### 제거 판정의 실행 대조

일반 Kotlin에서 1,904개 후보 위치에 관찰 호출을 넣었다. 정수 양 끝, 부호가 다른 0, 무한대와 NaN을 포함한 입력으로 1,605곳이 실행됐다. 계측본이 제거한 292곳과 겹친 곳은 0개였다. 도달 가능 대조군 67개는 모두 실행되고 유지됐으며, 도달 불가 대조군 70개는 모두 제거됐다. NaN 분기를 고의로 없앤 실험용 사본에서는 검사가 실제로 오류를 발견했다. [실행 대조 테스트](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ReachabilityWitnessTest.kt)

이 입력에서 실행되지 않았지만 유지된 곳은 7개였다. Boolean 조건의 결합 1곳, catch 내부 3곳, 인라인 람다 내부 3곳이다. 여기에는 코드가 실제로 도달 불가능하다는 추가 증명이 필요하다. 속성 읽기, 임의의 함수 호출, 외부 상태나 모든 제어 흐름에 대해 동치 여부를 결정한다는 보장은 없다.

### 별도로 확인한 범위

Opus는 컴파일러 후보의 SHA-256 `1dd827b653db4e06ae018e020843410ea1cb0f963a0065aeac7fec66a9c6e257`을 확인한 뒤 별도 디렉터리에서 재검증했다. 모듈 경계를 넘는 코루틴 두 묶음의 26개·14개 ID, 활성 반환에서 관측되는 람다 이름, 복원한 메서드 안의 람다, 혼합 enum과 큰 switch를 실행해 병합을 막는 차이가 없다고 판정했다. JVM 17에서 백엔드 스레드 4개로 세 번 빌드했을 때 카탈로그와 `scope.tsv`가 모두 같았다. 플랫폼 타입의 null·박싱 동일성, 값 클래스, 수신자 평가 순서, vararg 복사, 스마트 캐스트를 포함한 인자 사례 8개도 대조했다.

대입·문자열·가변 인자의 도달성을 추가한 후보 `c17b8b5e`에서 Opus는 구문별 26개 사례와 값 범위를 조합한 함수 21개를 실행했다. 추가로 제외된 변이 9개는 직전 버전에서 각각 활성화해도 입력 14개 모두 원래 값을 냈다. 실제 실행되는 대조군의 변이는 출력을 바꿨다.

이어진 Gradle 테스트에서 `suspendCoroutineUninterceptedOrReturn`에 직접 쓴 콜백의 반환 변이가 누락되는 회귀를 발견했다. Kotlin이 펼치는 콜백 자체와 내부에서 별도로 생성되는 선언을 구별한 후 기존 `pause`의 `ZeroReturn`이 복구됐다. 일반 결과 `pc4`와 해당 ID의 결과 `pc0`에서 중단·재개 부작용 순서 `pc`가 일치했다. [코루틴 반환 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ReturnMutationTest.kt)

Sonnet은 수정 JAR `f4bf94095bab67299eca4768faf33d7e9e812f5c8b8e1bb592ebd9baa389cbae`로 JVM 타깃 11·21과 문자열 결합 방식 `inline`, `indy`, `indy-with-constants`를 조합해 6개 빌드를 만들었다. JDK 11·17·21·25에서 호환되는 조합 15개를 `-Xverify:all`로 실행했다. 단일 소스 편집본과 무관 ID 대조 210건이 모두 일치했고, 카탈로그의 15개 ID를 하나씩 켠 총 225회 실행에서 예외나 바이트코드 검증 오류가 없었다.

Opus도 같은 `f4bf9409` JAR의 해시를 확인하고 승인했다. 시드 11·22로 `if`, `when`, 단락 조건, `Nothing`, `return`, `break`, `continue`, `catch`, `finally`를 조합한 함수 240개를 생성했다. 함수마다 입력 쌍 64개와 Boolean 반환값을 바꾸는 시드 6개를 실행했다. 관찰 지점 3,276개 중 1,796개가 실행됐고, 실행된 지점이 잘못 제거된 사례는 0개였다. 이 입력에서 실행되지 않았으나 남은 지점은 첫 후보에서 765개, 마지막 후보에서 586개였다. 코루틴 즉시 반환, 성공·null·실패로 지연 재개되는 반환, 같은 함수의 다른 반환 ID, 모듈 경계를 넘는 인라인 코루틴도 다시 대조했다.

구현 커밋 `bcf4e8e`를 `git archive`로 꺼내 빌드 캐시 없이 네 모듈을 다시 컴파일했다. 생성된 컴파일러·Gradle 플러그인·런타임·러너 JAR의 SHA-256은 로컬 배포와 각각 같았다. `0.0.0-audit.20261123.7`의 배포 좌표 5개가 검증을 통과했고, 별도 프로젝트에 설치한 예제에서 `KILLED` 2개, `SURVIVED` 2개가 나왔다. 일반 JAR에는 변이 호출이 없었다. [설치 검증](../scripts/release-smoke.mjs)

Windows Gradle에서 컴파일러 테스트 142개가 모두 통과했다. 소스 예제를 컴파일하는 테스트는 기본으로 `-Xverify-ir=error`를 사용한다. GitHub Actions의 Windows·Linux·배포·Android 작업은 계정 결제 또는 지출 한도로 시작되지 않았다. 로컬 Gradle과 Android 통합 실행의 결과는 같은 PR에 기록한다. [PR #240](https://github.com/Na2te/mutakt/pull/240)

- `RemoveUnitCall`은 하위 클래스의 fake override를 통해 해결되는 상속 호출을 제외한다. `@Suppress("mutakt")`를 프로퍼티 선언에 붙여도 초기값이나 setter를 억제하지 않는다. 직접 getter에 붙인 억제, 함수·클래스·파일 억제는 동작했다. 기존 공개 범위에 해당한다.
- 소스에 적힌 `&&`·`||`, 쉼표 키와 guard, 연산자가 들어간 주석·문자열·백틱 이름, CRLF와 보조 평면 문자에서 연산자 개수와 UTF-16 소스 좌표를 대조했다. 일반 빌드와 계측 비활성 빌드의 36줄 출력이 같았다. 같은 여섯 파일을 세 가지 순서로 컴파일했을 때 카탈로그의 ID와 좌표도 같았다.
- `suspend inline fun forward(block: () -> Int) = block()`에 넘긴 람다는 호출자를 직접 반환할 수 있다. 이 반환식을 별도 코루틴으로 이동했던 중간 구현은 비지역 반환에서 `NoClassDefFoundError`를 일으켰다. 최종 구현은 호출자 문맥이 필요한 반환 위치와 열을 `scope.tsv`의 `suspend_return`으로 기록한다. 중간 구현에서 관측한 지역 함수의 `ClassFormatError`와 익명 클래스 이름 변경도 회귀 테스트에 포함했다.
- 같은 캐시를 쓰는 같은 이름의 소비 프로젝트를 두 경로에 만들었다. 두 번째 카탈로그의 소스 경로는 두 번째 프로젝트를 가리켰다. 단독 K2 실행에서는 외부 인라인 코드 때문에 커진 주 생성자와 보조 생성자를 복원한 뒤에도 원본과 같은 값을 얻었다. [캐시 위치 회귀](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/CompilerWiringTest.kt)
- JVM 메서드 크기 상한은 Kotlin의 마지막 최적화 전에 적용된다. 반복 2,042회 예제에서 크기 상한은 153,352바이트였고, 같은 시점에 ASM으로 인코딩한 크기는 130,851바이트였다. 마지막 최적화까지 허용하면 실제 변이 메서드는 61,406바이트로 들어맞았다. 크기 보호를 적용한 빌드는 원래 61,393바이트 메서드를 복원해 본문 ID 1개를 제외했고, 안쪽 람다 ID 2개는 동작했다. 이 보수적인 제외가 남으며 `scope.tsv`의 `bytecode_fallback`에 근거와 개수가 남는다.
- 소비 프로젝트에서 Compose와 atomicfu JVM IR 변환을 실제로 켰다. 생성 클래스의 Compose 함수에 `Composer` 인자가 추가됐고 atomicfu 필드는 `java.util.concurrent.atomic.AtomicInteger`가 됐다. 일반 실행·비활성·다른 모듈 ID 출력은 모두 `down/up/other/positive`였다. ID 네 개를 각각 켜면 해당 비교만 달라졌다. Parcelize는 Android 35의 `Parcelable`로 별도 K2 컴파일했다. 생성된 `CREATOR.newArray(3)`을 포함한 출력은 일반·비활성에서 `3/down/up`, 키 비교 두 ID에서 각각 `3/up/down`, `3/up/up`였다. 이 실행은 JVM에서 했으며 실제 기기에서 Parcel을 쓰거나 읽는 경로는 측정 범위 밖이다.

## 11월 24일 후속 검증

| 재현한 문제 | 수정 및 검증 기준 |
|---|---|
| 외부 모듈의 `inline fun <reified T> tag()`가 만드는 익명 클래스의 이름이 계측만으로 `$tag$1`에서 `$tag$2`로 바뀌었다. Astra와 Opus가 일반 빌드, 계측 비활성, 다른 모듈 ID를 대조해 확인했다. | 동기적으로 완료되는 코루틴 반환은 원래 호출 위치에서 값을 한 번 계산한다. 혼합 enum 분기도 실행되는 본문을 한 번만 생성한다. `indy`와 `class`에서 세 함수의 반환값, 클래스 이름 전체, 객체 생성 횟수와 호출 흔적을 대조한다. 여섯 ID는 각각 연산자 하나만 바꾼 Kotlin과 비교한다. [외부 모듈 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ExternalInlineIdentityTest.kt) |
| 혼합 enum 분기에서 람다로 키를 계산하거나 분기 본문에 정수 switch가 있으면, 실행할 수 있는 비교도 생략됐다. | 일반 함수로 키를 계산하는 분기는 원래 순서대로 한 번 실행한다. Kotlin이 먼저 enum의 `ordinal()`을 읽는 경우는 그대로 보존한다. 잘못된 null이 필드 읽기 전에 던지는 NPE와 복원된 정수 키 세 개를 검사한다. [enum 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/MixedEnumResultTest.kt) |
| 불변 정수 `x - x`의 `ZeroReturn`과 `x < y && x >= y`의 두 번째 비교에 붙은 `ConditionalBoundary`가 점수 분모에 들어갔다. 두 변이는 가능한 입력 모두에서 원본과 같다. | 전자는 뺄셈을 덧셈으로 바꾸는 ID를 유지한다. 후자는 두 값이 같을 수 없음을 증명한 경로에서만 경계 ID를 뺀다. getter, 정수의 축소 변환, 같을 수 있는 두 값, 부동소수점 비교를 대조군에 넣었다. [정수 반환](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/FoldedReturnTest.kt) · [경계 비교](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ComparisonReachabilityTest.kt) · [Gradle 점수](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/RunMetadataTest.kt) |
| 큰 메서드에서는 Kotlin의 마지막 최적화에 앞서 유효한 본문 변이를 버렸다. `repeat(1)`을 2,042번 쓴 소비 함수의 상한 추정은 153,352바이트였다. | 인식한 JVM 백엔드에서 Kotlin 최적화를 사본에 적용하고 JVM 한도 안에 들어가는지 검사한다. 재현 함수의 실제 코드 길이는 마지막 명령까지 61,407바이트였다. 복구한 `:m#6`은 `g(1)`을 2에서 0으로 바꾸고, 안쪽 람다의 `#4`와 `#5`는 각각 1과 3을 반환했다. |

Gradle 소비 프로젝트의 단일 모듈 보고서와 집계 보고서를 함께 읽었다. `x > 0 && x <= 0`과 `x < y && x >= y`에서 보고된 ID 네 개가 각각 테스트에 잡혀 점수는 두 보고서 모두 100%였다. 불변 정수의 `x - x`는 덧셈 변이 하나가 잡혀 두 보고서 모두 1/1이었다. [점수 회귀](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/RunMetadataTest.kt)

기존 도달성 대조에서 실행되지 않았던 일곱 본문도 각각 검토했다. 하나는 `a || b` 뒤의 `!a && !b`, 세 개는 예외를 던진 조건과 모순되는 `catch` 본문, 세 개는 `x < y`에서만 증가하는 지역 변수가 양수이면서 `x >= y`인 경우였다. 검사에서는 본문의 비교와 같은 줄에서 실행되는 다른 조건을 소스 열로 구별한다. 예외를 낼 수 있는 다른 호출, 무조건 실행되는 쓰기, 반복마다 새로 바인딩되는 변수, 캡처된 람다의 지연 실행은 각각 살아 있어야 하는 대조군으로 뒀다. [실행 위치 대조](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ReachabilityWitnessTest.kt) · [예외 경로](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/CatchReachabilityTest.kt) · [지역 변수 쓰기](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/FlagReachabilityTest.kt)

외부 모듈의 suspend inline 전달 함수도 생산자를 일반 컴파일한 경우와 계측한 경우를 대조했다. 목록을 변환하거나 reified 타입을 검사한 뒤 위임하는 호출자의 반환 변이는 유지했다. 이전 `scoped` 실험의 소비자 함수 일곱 중 네 곳에 반환 변이가 남는다. 나머지 세 곳은 코루틴 람다를 생성하는 두 호출과 익명 객체를 생성하는 한 호출이다. 해당 반환에는 `suspend_return`을 기록한다. 이 세 곳을 복원하려면 호출자의 인라인 전개를 한 번만 유지하면서 원본 반환과 정상 완료 지점을 연결해야 한다. 외부 함수가 원래 continuation을 직접 보관해 나중에 재개하는 경우, 호출자에서만 그 객체의 정체성을 유지하면서 전달되는 값까지 바꾸는 데에는 제약이 있다. [모듈 경계 코루틴 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/SuspendInlineArgumentTest.kt)

구현 커밋 `eab1494`의 실행 기록은 다음과 같다. [PR #241](https://github.com/Na2te/mutakt/pull/241)

- 도달성 회귀 예제에서 일반 빌드가 추적 위치 1,917곳 중 1,614곳을 실행했다. 제거한 303곳과 실행한 위치의 교집합은 비어 있었다. 별도로 같은 커밋의 Gradle 산출물에 시드 11·22의 함수 240개를 적용했다. 추적 위치 3,276곳 중 실제 실행된 1,796곳은 모두 유지됐다. 주어진 입력에서 실행되지 않고 남은 위치는 584곳이었다. 일반 빌드, 비활성, 다른 모듈 ID의 출력과 호출 흔적은 같았다. [도달성 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/ReachabilityWitnessTest.kt)
- Astra는 네 개의 모듈 간 코루틴 예제에서 생산자 ID 65개와 소비자 ID 14개를 각각 켰다. 정상 값·예외·박스 정체성이 이전 대조 결과와 일치했다. 실제 `COROUTINE_SUSPENDED`는 두 모듈을 거쳐 같은 객체로 전달됐다. 지연 성공의 일반 반환값은 `1000`, 해당 ID의 반환값은 `0`이었고 실패 재개는 같은 예외를 전파했다. [중단 마커 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/SuspendInlineArgumentTest.kt)
- Opus는 두 Kotlin 파일을 직렬 및 백엔드 스레드 4개로 각각 컴파일했다. 클래스 3개, 카탈로그, 제외 기록이 바이트 단위로 일치했고 여섯 ID가 개별적으로 동작했다. `-Xno-optimize`에서도 46,954바이트 메서드는 세 변이를 유지했다. 변이본이 JVM 한도를 넘는 별도 예제에서는 64,950바이트의 원본이 복원됐고 안쪽 람다 ID 둘이 결과를 41에서 각각 40과 42로 바꿨다. [크기 경계 회귀](../compiler-plugin/src/test/kotlin/dev/mutakt/compiler/OptimizedSizeFallbackTest.kt)
- Windows의 새 체크아웃에서 `gradlew build`가 통과했다. 컴파일러 156개, Gradle 플러그인 283개, 런타임 6개는 모두 통과했다. 러너는 173개 중 162개가 통과했고, 자식 JVM에서 따로 활성화하는 예제 9개와 Linux·macOS 조건 테스트 2개는 건너뛰었다. 전체 결과는 607개 통과, 11개 건너뜀, 실패 0개였다.
- 같은 커밋에서 SDK 36으로 Android 통합 테스트 4개가 모두 통과했다. 라이브러리와 앱의 일반 AAR·APK, 변이 보고서, variant별 dry run을 검사했다. 로컬 배포 저장소의 `0.0.0-audit.20261124.1` 좌표 5개를 검증한 뒤, 별도 JVM 프로젝트에 설치해 `KILLED` 2개와 `SURVIVED` 2개를 확인했다. 일반 JAR의 바이트코드에는 변이 호출이 없었다. GitHub Actions는 계정 결제 제한으로 실행을 시작하지 못했다. [Android 통합 테스트](../gradle-plugin/src/test/kotlin/dev/mutakt/gradle/AndroidMutationTest.kt) · [독립 설치 검증](../scripts/release-smoke.mjs)
