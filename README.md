# mutakt

English | [한국어](README.ko.md)

mutakt checks whether your tests catch small changes to your Kotlin code. For example, changing `age >= 18` to `age > 18` gives the wrong answer for just one age. A test for age 30 still passes. A test for age 18 catches the change. The modified version is called a *mutant*.

## Quick start

Use **mutakt 0.2.1** with **Kotlin 2.4.21**. For Kotlin/JVM, use Gradle 8.3 or newer and run Gradle on JDK 17 or newer.

**1.** In `settings.gradle.kts`, add Maven Central to both the plugin and dependency repositories. If you declare dependency repositories in the module build file, add the second `mavenCentral()` there.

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

**2.** Add `io.github.na2te.mutakt` to the module's `build.gradle.kts`. Keep your existing test framework. Here is a complete example using JUnit Jupiter.

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt") version "0.2.1"
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
```

**3.** Run your tests, then run them against the mutants. On Windows, use `.\gradlew.bat`. Pass `-Pmutakt=true` only on mutation commands. [Runnable JVM example](examples/jvm/README.md)

```sh
./gradlew test
./gradlew mutate -Pmutakt=true
```

## Reading the results

Start with the survivors in the console. In the example, `isAdult(age)` returns `age >= 18` and the only test checks age 30.

```text
mutakt: 4 mutants, 2 survived, score 50%
  survived  src/main/kotlin/Age.kt:1:29  ConditionalBoundary
  survived  src/main/kotlin/Age.kt:1:25  TrueReturn
```

In `AgeTest.kt`, import `org.junit.jupiter.api.Assertions.assertFalse` alongside `assertTrue`. Add `assertTrue(isAdult(18))` to catch `ConditionalBoundary` (`>=` became `>`). Add `assertFalse(isAdult(17))` to catch `TrueReturn` (the function always returns `true`). Run `mutate` again and the score rises from **50% (2/4) to 100% (4/4)**. Some surviving mutants behave the same as the original for every input. Look for an observable difference before adding a test.

| Verdict | What it means |
|---|---|
| `KILLED` | The same test failure recurred with the mutant active, and the original passed. |
| `SURVIVED` | No test failed with the mutant active. |
| `TIMED_OUT` | The mutant repeatedly exceeded its time limit compared with the original. Counts as caught. |
| `CRASHED` | The test run ended without usable results. Check the log named in the report. |
| `UNSTABLE` | Repeated runs disagreed. Check the failing test for shared state or intermittent failures. |

The score is the percentage of mutants marked `KILLED` or `TIMED_OUT`, rounded down. Open the module's `build/mutakt/report.tsv` for mutant IDs, source locations and verdicts. `failures.tsv` identifies failing tests. If you see `score unavailable`, check `score_unavailable_reason` in `run-metadata.tsv`. An unresolved verdict withholds the whole score. If a module is skipped because it has no tests, `not-judged.txt` explains why.

### Reproduce one mutant

Copy the ID from `report.tsv` and run the same test task. For example, the boundary mutant in the JVM example is `:#1`.

```sh
MUTAKT_MUTANT=':#1' ./gradlew test --rerun -Pmutakt=true
```

In PowerShell, clear the variable afterwards so subsequent tests use the original code.

```powershell
$env:MUTAKT_MUTANT = ':#1'
.\gradlew.bat test --rerun -Pmutakt=true
Remove-Item Env:MUTAKT_MUTANT
```

## Multi-module and Android projects

| What you want to test | How to run it |
|---|---|
| One JVM module | Apply the plugin to the module and run `./gradlew :app:mutate -Pmutakt=true`. |
| A dependency with its consumer's tests | Apply Kotlin/JVM and mutakt to both modules. If `:app` directly depends on `:core` at test runtime, put `mutakt { targetProject.set(":core") }` in `app/build.gradle.kts`. Run `./gradlew :app:mutate -Pmutakt=true`. Results are in `app/build/mutakt/`. |
| All modules together | Run `./gradlew mutateAggregate -Pmutakt=true`. The root `build/mutakt/aggregate/report.tsv` lists each mutant once. |
| An Android variant | Use AGP 9 built-in Kotlin, pin Kotlin to 2.4.21, and keep `google()` and `mavenCentral()` in both repository blocks. `./gradlew :app:mutateDebug -Pmutakt=true` runs `testDebugUnitTest`. Open `app/build/mutakt/debug/report.tsv`. [Android example](examples/android/README.md) |

## Known limits

- mutakt tests mutations in Kotlin/JVM `main` sources and in Android application or library variants with local JVM tests. Kotlin Multiplatform and Android device or emulator tests are unsupported. Android has been tested with AGP 9.2.1 and 9.4.1, Gradle 9.8.2 and SDK 36.
- JUnit 5/6, Kotest, JUnit 4 and TestNG are supported. Test JVMs require Java 11 or newer, or Java 17 or newer for JUnit 6. The default `auto` mode uses Gradle when test task settings require it. To always use your test task, set `mutakt { testExecution.set("gradle") }`.
- Run `mutate` on its own. Concurrent builds, `clean` or changes to files your tests read can affect the result. Tests should clean up external resources they create, including databases and containers.

### Mutation operators

mutakt changes comparisons (`>=` → `>`), equality, Boolean logic, arithmetic and return values, and can remove calls that return `Unit`. To exclude a function, use `@Suppress("mutakt")`. To exclude a whole file, use `@file:Suppress("mutakt")`. Check `build/mutakt/catalog/scope.tsv` in the source module for skipped code (on Android, look under the variant).

A `smart_cast_skipped` entry marks a site where the original condition or call can affect a Kotlin smart cast. The score excludes that site from its denominator.

### Parallel runs (opt-in)

The default is one mutant at a time. With `mutakt { maxParallelForks.set(2) }`, two copies of the same suite can run at once. Use separate files, ports and databases for each copy. Keep the default if your tests share them.

## Troubleshooting

| Symptom | What to do |
|---|---|
| `tests fail without any mutant` | Read `build/tmp/mutate/baseline.log` (for Android debug, `build/tmp/mutateDebug/baseline.log`). Run the ordinary test task and check that at least one test passes. If custom Gradle hooks matter, use `testExecution.set("gradle")`. |
| A `KILLED` verdict seems wrong | Reproduce the affected ID from `report.tsv` and check for leftover test data. For intermittent failures, `mutakt { failureRepeats.set(3) }` increases the confirmation runs (default 2, range 1–5). |
| `the test JVM ended without reporting results` | Open the crash log named in the report. If the log shows that the original suite ran out of heap, increase the test JVM heap, for example `tasks.test { maxHeapSize = "2g" }` on Kotlin/JVM. |
| `@Timeout` or `withTimeout` fails only under `mutate` | Mutation testing adds execution time even for the original. Adjust the test's deadline or exclude timing-sensitive tests by tag for mutation runs. |
| Architecture rules (ArchUnit) reject `dev.mutakt.runtime.MutantSwitch` | Allow `dev.mutakt.runtime..` in the architecture rule, or exclude the architecture test's tag during mutation runs. |
| `FileNotFoundException` shows `?` on Windows | Move the project to a path the active Windows code page can represent. |
| `compileTestKotlin` reports `Cannot access ... it is internal` | If the build directory path contains a comma, set `layout.buildDirectory` to a path without one. |
