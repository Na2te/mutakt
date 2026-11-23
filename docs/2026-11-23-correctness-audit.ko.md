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
