# mutakt 구조

## 뮤테이션 테스트란

운영 코드에 일부러 작은 결함(변이체)을 하나 심고 테스트를 돌림.

- 변이체 없이 돌린 테스트가 앞뒤로 통과하는 가운데, 실패한 변이체를 격리해서 `failureRepeats`번(기본 2) 연달아 다시 돌려 매번 같은 테스트 실패와 성공·실패 수가 재현되면 **잡힘(KILLED)**
- 원본 대조 실행은 통과하고 격리한 변이체만 반복해서 시간 제한을 넘기면 **시간 초과(TIMED_OUT)**로 판정해 점수에 포함함
- 선택된 테스트가 모두 통과하면 **놓침(SURVIVED)**으로 기록함. 기본은 해당 모듈의 테스트이며 `targetProject`를 설정하면 소비자 모듈의 테스트로 대상 모듈의 변이를 판정함
- 테스트 JVM이 결과 없이 끝나면(`System.exit` 등) **원인 미확정(CRASHED)**: 종료 코드만으로 변이체와 실행 환경 중 무엇이 원인인지 알 수 없음
- 실패 재실행 결과가 다르거나 검증 중 원본 실행이 실패했다가 회복하면 **불안정(UNSTABLE)**: 잡힌 것으로 확정하지 않음. 원본 실행이 계속 실패하면 실행을 멈춤

점수는 잡힌 변이체와 시간 초과 변이체의 비율임. `CRASHED`나 `UNSTABLE`이 하나라도 있으면 해당 행을 보고서에 남기고, 백분율 대신 `score unavailable`을 출력함.

커버리지는 「실행됐는가」만 보지만, 뮤테이션 테스트는 「결과를 확인했는가」까지 봄.

## 한 번 돌 때 일어나는 일

```
./gradlew mutate -Pmutakt=true
```

1. **컴파일** (`gradle-plugin` → `compiler-plugin`)
   `-Pmutakt=true`가 있으면 Kotlin/JVM의 `compileMutaktKotlin` 또는 Android의 `compileMutakt<Variant>Kotlin`이 테스트용 클래스를 따로 컴파일함.
   플러그인은 비교 같은 변이 지점을 찾아 아래처럼 바꿔 넣고, 넣은 변이체를 목록 파일에 적음.

   ```kotlin
   // 원래 코드
   fun isAdult(age: Int) = age >= 18

   // 컴파일된 코드 (개념상)
   fun isAdult(age: Int): Boolean {
       val result =
           if (isGeneratedMutantActive(":app", 1)) age > 18        // ConditionalBoundary
           else if (isGeneratedMutantActive(":app", 0)) age < 18   // NegateComparison
           else age >= 18                         // 원래 식
       return if (isGeneratedMutantActive(":app", 3)) false    // FalseReturn
           else if (isGeneratedMutantActive(":app", 2)) true   // TrueReturn
           else result
   }
   ```

   `&&`·`||`는 오른쪽 식을 고른 연산자가 필요할 때만 계산하도록 바꾸고, 반환값 변이는 원래 식을 계산한 뒤 돌려줄 값만
   바꿈.

   - Kotlin/JVM 모듈과 지원하는 Android 앱·라이브러리의 로컬 단위 테스트에 적용함. 변이 컴파일과 테스트 클래스패스에 런타임 의존성을 추가함
   - 넘기는 옵션은 `enabled`·`catalog`·`module`·`exclude`(빌드 디렉터리). 컴파일러가 `-P` 값을 쉼표에서 나눠서 경로 값은 URL 인코딩함
   - 변이 빌드는 증분 컴파일을 끔. 바뀐 파일만 컴파일하면 목록이 그 파일의 변이체로 덮이고 번호가 겹침

2. **테스트 반복** (`gradle-plugin` → `runner`)
   `mutate` 태스크가 별도 JVM에서 러너를 띄움. 러너는
   - 변이체 없이 한 번 돌려(기준 실행) 테스트가 통과하는지와 걸린 시간을 확인하고(`test` 태스크의 `timeout` × `maxParallelForks`를 이 실행에만 씀. `test`에 `filter`가 있으면 그 필터가 빼던 테스트도 돌아서 추가로 10배의 여유를 줌. `timeout`이 없을 때만 제한 없음)
   - 변이체마다 테스트 JVM을 새로 띄워(`-Dmutakt.mutant=<번호>`, 환경 변수 `MUTAKT_MUTANT`) 같은 테스트를 돌리고 판정을 `build/tmp/mutate/report.tsv`에 한 줄씩 적음. 판정마다 진행 줄을 찍고, 실행 하나가 1분을 넘기면 1분마다 그 실행과 시간 제한을 찍음(출력 없는 작업을 끊는 CI 대비)
   - 직접 JUnit 모드에서는 `test` 태스크의 JDK·JVM 인자·시스템 프로퍼티·환경 변수·작업 폴더를 사용함. `auto`는 메서드 필터, `forkEvery`, 사용자 훅 등 Gradle의 실행이 필요한 설정을 발견하면 각 시도에서 실제 `Test` 태스크를 실행함. `test`가 꺼져 있으면 미판정 사유를 남김
   - 환경 변수는 구성 단계에 `test`에서 넣거나 바꾼 것과 뺀 것만 정함. 나머지는 실행할 때 `environmentVariablesPrefixedBy("")`로 Gradle 프로세스에서 읽음. ValueSource라 구성 캐시를 다시 써도 이번 빌드의 값임. 이 환경의 해시가 `mutate`의 입력이고, 셸이 폴더·세션·명령마다 바꾸는 변수(`PWD`·`SHLVL`·`=C:` 등)는 뺌
   - 테스트 클래스는 `test`의 include·exclude를 적용한 파일에서 `test`와 같은 순서로 고름. 안쪽 클래스(`@Nested`)와 JUnit 4 `Enclosed` 안 클래스는 Gradle처럼 바깥 클래스를 통해서만 돌림(`useTestNG()`면 따로 돌림)
   - 시간 제한에 걸리면 다른 변이 실행을 멈추고 원본 대조 실행과 더 긴 제한을 둔 변이 재실행으로 검증함. 반복 횟수와 대조 실행 시간에 따른 판정 조건은 README의 시간 제한 절에 있음
   - 테스트가 실패한 변이체는 다른 변이체 실행과 겹치지 않게 원본 실행 → 변이체 재실행 `failureRepeats`번(연달아, 기본 2) → 원본 실행 순서로 검증함. 앞뒤 원본이 통과하고 모든 재실행에서 같은 실패와 성공·실패 수가 재현되어야 `KILLED`임(처음 어긋난 재실행에서 멈추고 뒤 원본은 그대로 돎). 검증이 다르면 `UNSTABLE`이며, 반복해서 우연히 같은 실패가 난 경우까지 배제할 수는 없음
   - 끝까지 돌지 못한 실행(시간 초과·결과 없이 끝남) 뒤에는 변이체 없이 한 번 더 돌려 남은 상태가 테스트를 깨뜨리지 않는지 봄. 테스트가 실패하면 다시 돌려 또 실패할 때 멈춤. 통과하면 경고하고 이어 감(flaky 테스트 한 번으로 멈추지 않게). 시간을 넘기면 다시 돌리지 않고 멈춤
   - 실행이 끝날 때마다 테스트 JVM이 읽는 클래스 파일과 클래스패스 복사본과 빌드 루트 안의 jar가 그대로인지 봄. 바뀌었으면 그 파일을 밝히고 멈춤

3. **요약** (`gradle-plugin`)
   다 판정하면 `mutate`가 작업 파일을 `build/mutakt/report.tsv`로 옮김. 뒤이어 `mutateSummary`가 결과 파일을 읽어
   점수와 놓친·시간 초과·미확정 변이체의 위치(`경로:줄:열`)를, 판정하지 못했으면 그 까닭(`not-judged.txt`)을 출력함.
   `CRASHED`나 `UNSTABLE`이 있으면 점수 백분율을 공개하지 않고 미확정 개수와 `score unavailable`을 출력함.
   `mutate`가 UP-TO-DATE여도 돌고, 실패하거나 `enabled`·`onlyIf`로 건너뛰면 돌지 않음. 이번 빌드에서 돌았거나
   UP-TO-DATE로 확인된 `mutate`의 결과 파일을 빌드 서비스 `CurrentReports`가 기억해 가름.

프로세스는 아래처럼 이어짐. 윗단이 사라지면(취소·강제 종료) 아랫단이 알아채고 자기 아래를 모두 끝낸 뒤 스스로 끝남.

```
Gradle 데몬 → 러너 JVM(Main.kt) → 테스트 JVM(TestRunMain.kt, 실행마다 새로) → 테스트가 띄운 프로세스
```

## 왜 이렇게 만들었나

| 선택 | 이유 |
|---|---|
| Kotlin IR에서 변이 | 소스 연산에 대응하는 IR에서 변이 위치를 고름. 컴파일러가 넣은 `?.`·`?:`의 널 검사, data class가 생성한 멤버, 빌드 디렉터리에 생성된 소스는 제외함. `when`의 분기는 아래의 리터럴 판정 규칙을 따름 |
| 모든 변이체를 한 번에 컴파일 (mutant schemata) | 변이체마다 다시 컴파일하면 너무 느림. 한 번 컴파일하고 테스트 JVM을 띄울 때 켤 변이체 번호를 넘김. Android 로컬 단위 테스트는 variant별 테스트용 변이 클래스를 사용함. 기기 테스트 실행 설계는 `ANDROID.md`에 있음 |
| 리터럴 `when`의 분기 판정 | 널이 아닌 `Int`·Kotlin enum을 서로 다른 리터럴 하나씩과 비교하면 원래 `when`으로 먼저 일치한 분기의 번호를 구함. 원래 switch·enum의 널 예외를 보존하고, 변이가 켜지면 해당 비교만 반대로 적용해 본문 하나를 실행함. 값 목록·guard·다른 타입의 switch에는 기존 제외 규칙을 적용함 |
| 상수 접힘과 카탈로그 | 컴파일러가 접을 수 있는 식은 원본과 각 소스 변형을 따로 접어 문자열의 참조 동일성을 유지함. 컴파일 완료 후 모든 클래스에서 생성기가 넣은 스위치의 모듈과 번호를 읽어 카탈로그를 확정함. 사라진 ID는 `scope.tsv`의 `eliminated` 행에 기록함 |
| 다른 IR 플러그인보다 먼저 돎 | serialization은 `init` 블록·기본값을, power-assert는 `\|\|`의 오른쪽을 복사함. 이들이 먼저 돌면 복사본에 변이가 빠지거나 두 벌 생김. `-Xcompiler-plugin-order`로 정함. 대신 변이 빌드의 power-assert 그림은 피연산자 값이 빠지거나 틀림. 사용자가 순서를 거꾸로 주면 컴파일러가 순환으로 보고 멈춤 |
| JVM 메서드 하나에 넘칠 코드는 변이하지 않음 | JVM 메서드는 64KB까지임. 넘으면 `Method too large`로 깨짐. 변이 지점 하나가 많게는 70바이트쯤 늘리고, 원래 코드는 IR 노드당 2바이트로 어림함. 상수로 접히는 식은 노드 하나, 소스가 있는 inline 함수에 넘긴 람다는 펼쳐지는 횟수만큼 셈. 둘을 더해 64KB 안이고 지점이 500개 이하일 때만 변이함. 인라인되지 않는 람다·지역 함수·지역 클래스는 따로 메서드·클래스가 되어 따로 셈. `-Werror`에도 깨지지 않게 FIXED_WARNING으로 알림 |
| `@Suppress("mutakt")`로 함수·클래스·파일을 뺌 | 표준 라이브러리 애너테이션이라 의존성이 필요 없음. SOURCE 보존이지만 mutakt가 도는 IR 단계까지 남음. 컴파일러는 모르는 이름에 경고하지 않아 `-Werror` 빌드도 깨지지 않음. 호출이 많은 코드는 크기를 작게 어림해 `Method too large`가 날 수 있어 그때의 탈출구도 됨 |
| 변이 빌드의 `Test` 태스크에 `-XX:-DontCompileHugeMethods` | 변이를 넣은 메서드는 HotSpot이 JIT 컴파일하지 않는 8000바이트를 넘기 쉬움. 인터프리터로만 돌면 열 배 넘게 느려져 시간 제한이 있는 테스트의 결과가 바뀜. `jvmArgs`를 교체하면 실행 전에 기본값을 앞에 복구하고, 사용자 인자·인자 파일·인자 공급자의 명시적인 옵션은 존중함. `mutate`의 테스트 JVM도 같은 기본값을 받음 |
| 테스트 실행마다 새 JVM | 한 번 계산된 `lazy`·static 값, JDBC 드라이버 등록처럼 JVM에 남는 상태가 다음 실행에 이어지면 판정이 틀림. 클래스로더만 새로 만드는 방식은 JVM을 나눠 쓰다 `kotlin-reflect`·JDBC를 깨뜨렸음. 끝나지 않는 변이체는 그 JVM만 끝내면 됨. 대신 실행마다 JVM을 띄우는 시간(약 1초)이 듦 |
| 끝까지 돌지 못한 실행 뒤 변이체 없이 한 번 더 | 강제로 끝난 JVM은 `@AfterEach`·`finally`·shutdown hook이 돌지 못해 파일·DB에 상태를 남길 수 있음. 그 상태로 다음 변이체가 잘못 잡히면 점수가 말없이 오름 |
| 실행마다 새 `java.io.tmpdir`을 `test` 태스크의 임시 디렉터리에 | 프로젝트 안(`build/tmp`)에 두면 경로가 길어져 유닉스 도메인 소켓의 경로 한도(100자 남짓)를 넘고, Git처럼 위로 올라가며 찾는 도구가 사용자 프로젝트를 찾음. 이름도 4자로 짧게 둠. 그 경로에 코드 페이지로 쓸 수 없는 글자가 있으면 명령줄에서 `?`로 깨져서 `build/tmp/mutate`에 둠 |
| 시간 초과면 두 배 제한으로 한 번 더 | 백신 등으로 잠깐 느려진 실행을 시간 초과로 잡으면 점수가 부풀음. 정말 끝나지 않는 변이체는 그만큼 늦게 판정됨 |
| 시간 초과는 단독으로 확인 | 원본 대조 실행 사이에 변이체를 다시 실행함. 대조 실행 시간에 비해 충분히 긴 제한을 넘긴 검증이 두 번 연속 필요하며, 마지막에는 원본 실행을 끼우지 않은 변이체 재실행도 시간 초과여야 함. 대조 실행이 재시도 후 회복되면 `UNSTABLE`, 끝내 회복되지 않으면 실행을 중단함 |
| 실행 시도마다 새 자원 이름 제공 | 실행 디렉터리의 절대 경로로 만든 UUID를 `mutakt.runId`와 환경 변수 `MUTAKT_RUN_ID`로 전달함. 기준·대조·재시도마다 다르고 하위 프로세스는 환경 변수를 물려받음. Gradle의 한 실행 안 테스트 포크는 UUID를 공유하므로 포크별 자원에는 `org.gradle.test.worker`도 붙임. 작업 번호는 재사용됨. 테스트가 직접 이 이름을 써야 하며 외부 DB·고정 포트·파일을 자동으로 격리하지는 않음 |
| 선택적인 테스트 JVM 슬롯 예산 | `maxConcurrentTestProcesses`를 정하면 실제 변이 동시 실행 수를 `min(maxParallelForks, 예산 / 실행당 슬롯 수)`로 줄임. 직접 실행은 실행당 1개, Gradle 실행은 원래 `test.maxParallelForks`개 슬롯으로 계산하며 한 실행도 담지 못하는 예산은 거부함. Gradle·도우미·외부 프로세스와 네이티브 메모리는 포함하지 않고 실행 중 태스크 훅의 포크 수 변경도 반영하지 못함. 테스트 힙 설정은 유지하며 자동 메모리 제한은 없음. 시간 제한 배수에는 줄어든 동시 실행 수를 씀 |
| 테스트 JVM 병렬 실행은 기본으로 끔 | `mutakt { maxParallelForks = N }`으로 켬. JVM마다 테스트 전체를 돌려서 같은 테스트가 자기 자신과 동시에 돎. 고정 파일·포트·DB를 쓰는 테스트는 서로 부딪쳐 판정을 틀리게 함(Gradle `test`의 같은 이름 옵션은 테스트 클래스를 나눠 돌려 겹치지 않음). 위험 표와 판단 방법은 README의 Parallel runs 절 |
| 한 Gradle 실행에서 `mutate`는 한 번에 하나씩 | 같은 빌드의 모듈은 빌드 서비스를 공유하고, 한 번에 실행된 composite build의 변이 태스크도 차례로 실행함. 별도로 시작한 Gradle 빌드나 같은 실행의 일반 `test` 태스크와는 겹칠 수 있음 |
| `-Pmutakt=true`일 때만 변이 | 변이 클래스는 테스트용 컴파일에 들어가고 일반 JAR·배포본은 원본 클래스로 만들어짐. 변이 빌드의 Maven·Ivy 게시는 테스트가 읽는 루트 빌드 디렉터리 안 파일 저장소에만 허용함 |
| `report.tsv`는 다 판정한 뒤에만 옮김, 요약은 별도 태스크 | 도중에 멈춘 실행이 일부만 담은 결과를 완성된 것처럼 남기지 않음. 요약을 나눠서 UP-TO-DATE여도 점수가 보이고, 실패하면 지난 점수가 보이지 않음 |
| runtime은 의존성 없는 Java 8 라이브러리 | 사용자 모듈 클래스패스에 들어감. Kotlin으로 쓰면 kotlin-stdlib이 따라 들어가 고정한 버전을 올리고, Java 17용이면 Java 8·11 대상 모듈이 받지 못함 |
| runner는 Java 11, 컴파일러 플러그인에 의존하지 않음 | 러너는 사용자 테스트 JVM과 같은 JDK에서 자기 의존성으로 돌고, 그 jar와 의존성은 테스트 JVM 클래스패스에도 붙음. 테스트 JVM에서는 실제 test 태스크의 클래스패스가 먼저라 사용자가 고른 라이브러리 버전을 씀. Launcher도 그 클래스패스의 버전으로 고름. 기본 testRuntimeClasspath에 맞추면 다른 소스 세트의 JUnit 버전을 덮어씀. 컴파일러 플러그인은 Java 17용이고, 테스트 JVM에 올라가면 사용자 테스트의 ServiceLoader가 그 등록 파일을 찾음. 그래서 목록 파일을 직접 읽음 |
| gradle-plugin은 Kotlin Gradle 플러그인 API에만 compileOnly로 의존 | 루트에 serialization만 둔 빌드 등에서는 mutakt에 API만 보임. 본체에만 있는 증분 컴파일 설정은 리플렉션으로 부르고, 세터가 없으면 예외로 멈춤. API를 배포 의존성에 넣으면 그 BOM이 사용자의 Kotlin 플러그인 버전을 말없이 올림 |
| gradle-plugin은 Kotlin 언어·API 2.0으로 내고 kotlin-stdlib을 배포 의존성에서 뺌 | build-logic(kotlin-dsl)은 Gradle에 든 Kotlin(8.3은 1.9)으로 이 플러그인을 읽고, 그 표준 라이브러리로 돌림. 그래서 지원하는 가장 낮은 Gradle 8.3에서도 컨벤션 플러그인으로 쓸 수 있음 |

## 다른 모듈의 테스트로 판정

테스트를 가진 소비자 프로젝트에서 `mutakt { targetProject.set(":core") }`로 소스 프로젝트를 고르고
`./gradlew :app:mutate -Pmutakt=true`를 실행함. 두 프로젝트 모두 Kotlin/JVM과 mutakt를 적용해야 하며,
대상은 같은 빌드의 절대 프로젝트 경로이자 소비자의 직접 테스트 런타임 프로젝트 의존성이어야 함.
포함 빌드, 전이 의존성만 있는 대상, Android·Kotlin Multiplatform 소스는 이 선택으로 지원하지 않음.

`configureMutationTarget`은 소스의 별도 `mutakt` 컴파일 출력을 소비자 `Test` 클래스패스 앞에 둠.
테스트와 소비자의 테스트 전용 main(`mutakt`) 컴파일 의존성에도 앞세워 inline 코드의 복사본에 변이가
들어가게 함. 일반 main 컴파일과 JAR는 원본을 유지함. 직접 실행과 실제 Gradle 실행 모두 소비자의
테스트 설정을 쓰며, 소스 프로젝트에는 테스트나 JUnit이 없어도 됨.

목록과 변이체 ID·소스 위치는 소스 프로젝트 것을 쓰고 결과는 소비자의 `build/mutakt/report.tsv`에 씀.
소비자마다 한 대상을 선택하며 이 태스크 자체는 다른 프로젝트의 보고서를 합치지 않음. 설정하지 않으면 기존처럼
자기 프로젝트의 변이를 판정함. 진입점은 `MutaktGradlePlugin.configureMutationTarget`임.

## 빌드 보고서 합산

루트에서 `./gradlew mutateAggregate -Pmutakt=true`를 실행하면 같은 빌드에 등록된 변이 태스크(등록된
Android 변형 포함)를 실행하고 결과를 합침. 구성 캐시를 지원함. 루트의
`build/mutakt/aggregate/report.tsv`는 기존 보고서와 같은 열을 쓰고 변이체마다 한 행을 남김.
`tasks.tsv`는 `task`, `current`, `report`, `catalog`, `reason`, `metadata` 열에 태스크·현재성·입력 경로·미판정 사유·모듈 실행 메타데이터 경로를 기록함.

모듈 경로를 포함한 ID로 중복을 제거하고 연산자·파일·줄·열이 다르면 목록 식별 충돌로 중단함.
한 테스트 묶음에서 `KILLED`, 다른 곳에서 `SURVIVED`이면 `KILLED`로 합치지만 `UNSTABLE`이나 `CRASHED`가
있으면 미확정 상태를 유지함. 진단 열도 중복 없이 합침. 선택한 목록의 ID에 판정 행이 없거나 건너뛴
태스크 또는 미확정 결과가 있으면 백분율 대신 `score unavailable`을 출력함. 소스 모듈에 자체 테스트가
없어도 소비자 보고서가 그 목록을 모두 판정했다면 고유 변이체 점수를 낼 수 있음.

`CurrentReports`로 이번 실행 또는 UP-TO-DATE 확인을 거친 보고서만 읽고, 건너뛴 태스크의 옛 결과는
읽지 않음. 사용자 지정 보고서 경로도 따르며 모듈별 출력은 분리해야 함. 합산 출력으로 입력 보고서나
목록을 덮어쓰지 못하게 함. 자료는 로컬 빌드 디렉터리에 남고 보통의 `clean`으로 지워짐. 자동 업로드나
전체 테스트 표준 출력 수집은 하지 않음. 선택한 목록만 합치며 전체 소스·변이 지원 범위 또는 포함 빌드까지
포괄한다고 주장하지 않음.

`run-metadata.tsv`에는 요청한 실행 방식과 실제 방식, 테스트 필터 적용 여부, 병렬도와 스냅샷 한도가 남음.
요약에는 테스트 태스크와 실제 소스 프로젝트·Android variant가 표시됨. `scope_file`은 소스 프로젝트에서
컴파일러의 `scope.tsv`에 이르는 상대 경로임. `skipped_range` 행은 억제한 식·선언의 양 끝 위치와 크기 제한
또는 메서드 복원으로 빠진 변이 지점의 줄 범위를 기록함.

실패한 변이 실행은 `failures.tsv`에 변이체·시도 순번·테스트 ID·예외 클래스·확인 가능한 테스트 줄을 기록함.
변이체를 검증하던 중 원본 대조 실행의 테스트가 실패하면 `control_failure` 행에 해당 변이체 ID와 대조 실행의 실패 정보를 남김.
판정기는 기존 보고서의 실패 ID로 반복 결과를 비교함. 진단 한도는 시도당 64 KiB, 태스크당 1 MiB이며
일부 행이 빠지면 `truncated`로 표시함. 중첩 Gradle 실행에서 같은 ID의 성공과 실패가 섞이면 보고서와
진단 모두 그 ID를 불확실한 것으로 표시함.

## 모듈

| 모듈 | Java | 하는 일 | 먼저 읽을 파일 |
|---|---|---|---|
| `runtime` | 8 | 생성된 코드의 스위치(`MutantSwitch.isGeneratedMutantActive`)와 공개 조회 함수(`isMutantActive`). `-Pmutakt=true`일 때 사용자 테스트 클래스패스에 들어감 | `MutantSwitch.java` |
| `compiler-plugin` | 17 | IR을 돌며 변이체를 넣고 목록 파일을 씀 | `MutationTransformer.kt` → `ComparisonOperator.kt` |
| `runner` | 11 | 변이체마다 테스트 JVM을 띄워 판정. 사용자 테스트 JVM과 같은 JDK에서 돎 | `MutationRunner.kt` → `ForkedTests.kt` → `TestRunMain.kt` |
| `gradle-plugin` | 17 | 위 셋을 사용자 빌드에 연결하고 `mutate`·`mutateSummary` 태스크를 제공 | `MutaktGradlePlugin.kt` → `MutateTask.kt` |

compiler-plugin과 gradle-plugin은 Gradle과 Kotlin 컴파일러 안에서 돌아서 17용임. `MutaktGradlePlugin.kt`에는 클래스가
둘 있음. 진입점 `MutaktGradlePlugin`은 Gradle API만 써서 Gradle 버전과 Kotlin Gradle 플러그인 API가 보이는지 확인하고,
Kotlin Gradle 플러그인이 찾는 본체 `MutaktKotlinSupportPlugin`을 적용함. Gradle이 8.3보다 낮으면 본체 없이 경고만 남겨
평소 빌드는 그대로 돎. `-Pmutakt=true` 빌드는 멈추고, `mutate`는 실행하면 실패하는 빈 태스크임. `mutakt { }` 확장은
만들지 않음. 만들면 build-logic이 그 접근자를 Gradle에 든 Kotlin으로 컴파일하는데, 8.1 이하의 Kotlin은 mutakt 클래스의
메타데이터(2.0)를 읽지 못해 멈춤.

## 파일

| 파일 | 쓰는 쪽 → 읽는 쪽 | 형식 |
|---|---|---|
| `build/mutakt/catalog/mutants.tsv` | 컴파일러 플러그인 → 러너 | 머리글 + `id 연산자 파일 줄 열`. 변이 컴파일의 출력이며 빌드 캐시가 변이 클래스, `scope.tsv`, `scope.sha256`과 함께 복원함. Android에서는 `build/mutakt/<variant>/catalog/` 아래에 있음 |
| `build/mutakt/report.tsv` | 러너 → `mutateSummary` 태스크 | `id 연산자 파일 줄 판정 열`, 머리글 없음. 판정마다 한 줄씩 `build/tmp/mutate/report.tsv`에 덧붙이고 다 판정하면 이 자리로 옮김 |
| `build/mutakt/not-judged.txt` | `mutate` → `mutateSummary` 태스크 | 변이체를 판정하지 못한 까닭 한 문장(테스트 클래스 없음, `test` 꺼짐). 그럴 때만 있음 |
| `build/mutakt/failures.tsv` | 러너 → `mutate`·`mutateSummary` | 변이 실행이나 검증용 원본 대조 실행에서 수집한 구조화된 실패 기록이 있을 때 생성함 |
| `.gradle/mutakt/locks/` | `mutate`·러너 | 모듈의 작업 디렉터리마다 태스크 잠금(`<키>.mutate.lock`)과 러너 잠금(`<키>.runner.lock`). 태스크는 무엇이든 지우거나 쓰기 전에 태스크 잠금을 잡고 러너 잠금이 비었는지 보며, 러너는 작업 디렉터리에 쓰기 전에 러너 잠금과 작업 디렉터리 안의 `.runner.lock`을 잡아 끝날 때까지 쥠. 직접 띄운 러너(`--lock-file` 없이)는 러너 잠금 대신 태스크 잠금을 먼저 잡고 `.runner.lock`도 쥐어, 태스크가 준비하는 동안 시작하지 않고 도는 동안 태스크가 시작하지 않음. 같은 `--root-dir`·`--work-dir`일 때만 같은 잠금이고, 잠금 파일 이름의 키 규칙은 러너(`MutateLockPaths`)와 플러그인(`MutateLockFiles`) 시험이 같은 값으로 고정함. `clean`이 지우지 않고, Windows에서는 쥐는 동안 지워지지 않음. 잠근 뒤 무작위 값을 써서 이름으로 다시 읽어 확인함. POSIX에서는 쥐는 동안 지워지거나 바뀔 수 있음. 러너가 도는 동안은 한 곳(`.gradle/mutakt/locks`나 `build/tmp/mutate`)만 지워져도 다른 곳의 잠금이 두 번째 실행을 막지만, 태스크가 러너 앞뒤로 준비·게시하는 동안이나 두 곳이 다 지워지면 새 잠금이 잡힐 수 있어 쥔 쪽이 확인함: 러너는 250ms마다와 판정을 적기 직전에 자기 잠금(파일 키)과 `mutate`가 쥔 태스크 잠금(`--task-lock-token`, 태스크가 쓴 값)을 보고, 잃으면 테스트 JVM을 끝내고 종료 코드 4로 멈춤. 태스크는 띄운 러너를 멈출 수 없어 러너에게 맡기고, 러너를 띄우기 전·끝난 뒤·결과를 내놓기 전후에 확인해 잃으면 내놓은 것을 거두고 실패함. 지키는 것은 `build/tmp/mutate`의 작업 파일이고, 선언한 출력(`build/mutakt/report.tsv` 등)은 Gradle이 실행 기록이 없을 때 태스크보다 먼저 지울 수 있음. mutakt끼리만 지키는 잠금 |
| `build/tmp/mutate/` | `mutate`·러너 | 작업 디렉터리. 테스트 클래스 목록, 인자 파일(`java-N.args`), 기준 실행 로그(`baseline.log`. 표준 출력·오류는 UTF-8, UTF-8로 읽을 수 없는 부분은 `test`의 `file.encoding`), 실행마다 만드는 `run-*/` |
| `build/tmp/mutate/cp/` | 러너 | 실행 전에 복사한 테스트 클래스패스. 모든 디렉터리와 Gradle 의존성 저장소(`caches/modules-2/files-2.1`에서 내용의 SHA-1이 디렉터리 이름과 같은 파일) 밖의 jar를 복사하고, 기준 실행과 모든 변이체가 이 복사본을 읽음. `-javaagent` jar도 같은 규칙으로 복사해 인자를 복사본으로 바꾸고(옵션은 그대로), 복사한 디렉터리·jar의 AGP `com/android/tools/test_config.properties`가 빌드 루트 안의 절대 경로로 가리키는 매니페스트·리소스·애셋·리소스 APK도 복사해 복사본 설정만 그쪽을 가리키게 고침. 복사 뒤 모든 원본을 다시 읽어 바뀌었으면 한 번 다시 복사하고 또 바뀌면 멈춤. 한 빌드의 결과라는 보장은 아님. 크기 상한(`snapshotMaxBytes`·`snapshotMaxFiles`)을 넘거나, 복사한 클래스패스 jar의 매니페스트에 `Class-Path`가 있으면 실패함(저장소 jar는 그 자리에서 읽어 검사하지 않음). 매니페스트에 `Class-Path`·`Boot-Class-Path`가 있거나 매니페스트를 읽을 수 없는 에이전트 jar는 복사하지 않고 인자를 그대로 둬 그 자리에서 읽음. 실행마다 `cp/<n>`에 만들고 끝날 때 지움. 남은 것(취소·강제 종료·잡힌 파일)은 다음 러너가 시작할 때 지우고, 못 지우면 경고만 함 |
| `<java.io.tmpdir>/mutakt-runs-<사용자>/` | 러너 | 실행마다 만드는 임시 디렉터리의 소유 기록(빈 파일, 이름에 디렉터리 이름·pid·시작 시각·호스트·식별자). 사용자마다 따로 두고 소유자만 쓰는 디렉터리일 때만 씀. `clean` 뒤에도 남아, 끝난 러너가 남긴 디렉터리를 다음 러너가 확인하고 지움. 식별자는 Windows에서 볼륨 일련번호·128비트 파일 ID(NTFS·ReFS만)와 만든 시각, 그 밖에서 장치·inode. 식별자는 다시 쓰일 수 있어, 디렉터리에 붙인 무작위 토큰(사용자 정의 속성 `mutakt.owner`. xattr·대체 데이터 스트림이라 목록에 보이지 않음)도 기록과 같아야 지움. 이 속성을 지원하지 않는 파일 시스템에서는 기록하지 않음. 이전 버전의 `run-*/tmpdir.txt`는 따르지 않고 남겨 둠 |

두 tsv의 열은 컴파일러 플러그인·러너·Gradle 플러그인이 각자 읽고 씀. 열을 바꾸면 모두 함께 바꿈.

번호의 모듈 부분은 인쇄 가능한 ASCII만 씀. 나머지 글자와 `%`는 `%`와 UTF-16 코드 네 자리로 바꿈(`:café#0` →
`:caf%00E9#0`). 번호는 테스트 JVM의 명령줄로 넘어감. 시스템 코드 페이지에 없는 글자가 깨지면 켤 변이체를 찾지 못해
모두 놓친 것으로 나옴.

## 용어

| 용어 | 뜻 |
|---|---|
| IR | 컴파일러가 소스를 바이트코드로 바꾸기 전의 중간 트리. 컴파일러 플러그인은 이 트리를 고침 |
| 변이체 (mutant) | 결함을 하나 심은 코드 버전. 여기서는 번호(id) 하나로 켜고 끔 |
| 변이 연산자 | 결함을 만드는 규칙. 예: `<`를 `>=`로 |
| 기준 실행 | 변이체 없이 돌리는 테스트 실행. 테스트가 통과하는지 보고 시간 제한의 기준이 됨 |
| 점수 | 전체 변이체 중 `KILLED`와 `TIMED_OUT`의 비율. `CRASHED`나 `UNSTABLE`이 있으면 `score unavailable`로 표시 |
