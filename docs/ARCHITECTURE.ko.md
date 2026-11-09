# mutakt 구조

## 뮤테이션 테스트란

운영 코드에 일부러 작은 결함(변이체)을 하나 심고 테스트를 돌림.

- 테스트가 실패하면 **잡힘(KILLED)**: 테스트가 그 결함을 막아 줌
- 모두 통과하면 **놓침(SURVIVED)**: 그 동작을 확인하는 테스트가 없음

커버리지는 「실행됐는가」만 보지만, 뮤테이션 테스트는 「결과를 확인했는가」까지 봄.

## 한 번 돌 때 일어나는 일

```
./gradlew mutate -Pmutakt=true
```

1. **컴파일** (`gradle-plugin` → `compiler-plugin`)
   `-Pmutakt=true`가 있으면 Kotlin 컴파일러에 mutakt 컴파일러 플러그인을 걸어 `main` 소스를 컴파일함.
   플러그인은 비교 같은 변이 지점을 찾아 아래처럼 바꿔 넣고, 넣은 변이체를 목록 파일에 적음.

   ```kotlin
   // 원래 코드
   fun isAdult(age: Int) = age >= 18

   // 컴파일된 코드 (개념상)
   fun isAdult(age: Int) =
       if (isMutantActive(":app", 1)) age > 18        // ConditionalBoundary
       else if (isMutantActive(":app", 0)) age < 18   // NegateComparison
       else age >= 18                         // 원래 식
   ```

2. **테스트 반복** (`gradle-plugin` → `runner`)
   `mutate` 태스크가 별도 JVM에서 러너를 띄움. 러너는
   - 변이체 없이 한 번 돌려 테스트가 통과하는지와 걸린 시간을 확인하고
   - 변이체마다 테스트 JVM을 새로 띄워(`-Dmutakt.mutant=<번호>`) 같은 테스트를 돌리고 판정을 결과 파일에 한 줄씩 적음
   - 테스트 JVM은 `test` 태스크의 JDK·JVM 인자·시스템 프로퍼티·환경 변수·작업 폴더를 그대로 씀

3. **요약** (`gradle-plugin`)
   결과 파일을 읽어 점수와 놓친 변이체의 위치를 출력함.

## 왜 이렇게 만들었나

| 선택 | 이유 |
|---|---|
| 바이트코드가 아니라 IR에서 변이 | 기존 도구(PIT)는 바이트코드를 바꿔서, Kotlin 컴파일러가 만든 널 검사·data class 멤버·코루틴 코드까지 변이함. 그런 변이체는 테스트로 잡을 수 없어 결과를 흐림. IR 단계에는 아직 사용자가 쓴 코드만 있음 |
| 모든 변이체를 한 번에 컴파일 (mutant schemata) | 변이체마다 다시 컴파일하면 너무 느림. 한 번 컴파일하고, 테스트 JVM을 띄울 때 켤 변이체 번호만 넘김. 같은 APK로 기기 테스트도 돌릴 수 있게 됨 |
| 테스트 실행마다 새 JVM | 한 번 계산된 `lazy`·static 값, JDBC 드라이버 등록처럼 JVM에 남는 상태가 다음 실행에 이어지면 판정이 틀림. 클래스로더만 새로 만드는 방식은 JVM을 나눠 쓰다 `kotlin-reflect`·JDBC를 깨뜨렸음. 끝나지 않는 변이체는 그 JVM만 끝내면 됨. 대신 실행마다 JVM을 띄우는 시간(약 1초)이 듦 |
| 테스트 JVM 병렬 실행은 기본으로 끔 | `mutakt { maxParallelForks = N }`으로 켬. JVM마다 테스트 전체를 돌려서 같은 테스트가 자기 자신과 동시에 돎. 고정 파일·포트·DB를 쓰는 테스트는 서로 부딪쳐 판정을 틀리게 함(Gradle `test`의 같은 이름 옵션은 테스트 클래스를 나눠 돌려 겹치지 않음). 위험 표와 판단 방법은 README의 Parallel runs 절 |
| `-Pmutakt=true`일 때만 변이 | 평소 빌드와 배포 산출물에 변이체가 섞이지 않게 함 |

## 모듈

| 모듈 | 하는 일 | 먼저 읽을 파일 |
|---|---|---|
| `runtime` | 변이체 스위치(`isMutantActive`). 사용자 앱에 함께 들어감 | `MutantSwitch.java` |
| `compiler-plugin` | IR을 돌며 변이체를 넣고 목록 파일을 씀 | `MutationTransformer.kt` → `ComparisonOperator.kt` |
| `runner` | 변이체마다 테스트 JVM을 띄워 판정 | `MutationRunner.kt` → `ForkedTests.kt` |
| `gradle-plugin` | 위 셋을 사용자 빌드에 연결하고 `mutate` 태스크를 제공 | `MutaktGradlePlugin.kt` → `MutateTask.kt` |

## 파일 두 개

| 파일 | 쓰는 쪽 → 읽는 쪽 | 형식 |
|---|---|---|
| `build/mutakt/catalog/mutants.tsv` | 컴파일러 플러그인 → 러너 | 머리글 + `id 연산자 파일 줄 열` |
| `build/mutakt/report.tsv` | 러너 → `mutate` 태스크 | `id 연산자 파일 줄 판정 열`, 판정마다 한 줄씩 `build/tmp/mutate/report.tsv`에 덧붙이고 다 판정하면 이 자리로 옮김 |

## 용어

| 용어 | 뜻 |
|---|---|
| IR | 컴파일러가 소스를 바이트코드로 바꾸기 전의 중간 트리. 컴파일러 플러그인은 이 트리를 고침 |
| 변이체 (mutant) | 결함을 하나 심은 코드 버전. 여기서는 번호(id) 하나로 켜고 끔 |
| 변이 연산자 | 결함을 만드는 규칙. 예: `<`를 `>=`로 |
| 점수 | 잡은 변이체 비율. 시간 초과도 잡은 것으로 셈 |
