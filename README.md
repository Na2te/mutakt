# mutakt

English | [한국어](README.ko.md)

mutakt checks whether your tests catch small changes to your Kotlin code. For example, changing `age >= 18` to `age > 18` gives the wrong answer for just one age. A test for age 30 still passes. A test for age 18 catches the change. The modified version is called a *mutant*.

## Compatibility

**Match the Kotlin compiler version exactly, including the patch. You can choose Gradle and Android Gradle Plugin (AGP) versions independently within their compatibility ranges.** mutakt selects the corresponding compiler plugin automatically.

| Kotlin compiler | mutakt | Minimum Gradle with mutakt (JVM) |
|---|---|---|
| 2.4.21 | 0.2.1 or 0.2.2 | 8.3 |
| 2.5.0 | 0.2.2 | 8.14 |

### Kotlin/JVM

The [Kotlin Gradle plugin](https://kotlinlang.org/docs/gradle-configure-project.html) sets a minimum of Gradle 7.6.3 for Kotlin 2.4.21 and Gradle 8.14 for Kotlin 2.5.0. mutakt itself uses an API introduced in Gradle 8.3.

JVM projects do not require AGP. Run Gradle on JDK 17 or newer, choosing a [JDK supported by your Gradle version](https://docs.gradle.org/current/userguide/compatibility.html). For Gradle 8.3, use JDK 17. Test JVMs require Java 11 or newer, or Java 17 or newer for JUnit 6.

**0.2.1** passed the [JVM example](examples/jvm/README.md) with Kotlin 2.4.21 on Gradle 8.3 and 9.9.4. We installed the **local 0.2.2 candidate** in a separate project for each of the 36 combinations below. Each run verified the four expected mutation verdicts and checked that the ordinary JAR contained no mutation gates.

| Kotlin | Gradle versions that passed | JDK running Gradle |
|---|---|---|
| 2.4.21 | 8.3, 8.4, 8.5, 8.6, 8.7, 8.8, 8.9, 8.10.2, 8.11.1, 8.12.1, 8.13, 8.14, 8.14.9 | 17 |
| 2.5.0 | 8.14, 8.14.4, 8.14.9 | 17 |
| 2.4.21 and 2.5.0 | 9.0.0, 9.1.0, 9.2.1, 9.3.1, 9.4.1, 9.5.0, 9.6.0, 9.7.0, 9.8.1, 9.9.4 | 21 |

We also checked the lower bounds. With Kotlin 2.4.21, mutakt rejected mutation testing on Gradle 8.2.1. With Kotlin 2.5.0, the Kotlin plugin rejected Gradle 8.13 during configuration.

### Android local unit tests

Use AGP 9 with built-in Kotlin. **Gradle 9.6.0 with AGP 9.2.1 or 9.3.1** passed with Kotlin 2.4.21 on mutakt 0.2.1 and with both Kotlin versions on the 0.2.2 candidate. Either pair lets you keep Gradle and AGP when moving to Kotlin 2.5.0.

Check [AGP's minimum Gradle version](https://developer.android.com/build/releases/about-agp#updating-gradle) first. The last column lists 18 Gradle and AGP pairs. We ran each pair with both Kotlin versions on the local 0.2.2 candidate. All 36 combinations passed the [direct checks and the full mutation run](ANDROID.md#compatibility-verification), including verification of the ordinary AAR.

| AGP tested | Minimum Gradle | 0.2.1 (Kotlin 2.4.21) | 0.2.2 candidate (both Kotlin versions) |
|---|---|---|---|
| 9.0.1 | 9.1.0 | 9.9.4 | 9.1.0, 9.9.4 |
| 9.1.1 | 9.3.1 | 9.9.4 | 9.3.1, 9.9.4 |
| 9.2.1 | 9.4.1 | 9.6.0, 9.9.4 | 9.4.1, 9.6.0, 9.9.4 |
| 9.3.1 | 9.5.0 | 9.6.0 | 9.5.0, 9.6.0, 9.7.0, 9.9.4 |
| 9.3.3 | 9.5.0 | 9.9.4 | 9.5.0, 9.9.4 |
| 9.4.1 | 9.6.0 | 9.9.4 | 9.6.0, 9.8.1, 9.9.4 |
| 9.5.3 | 9.6.0 | 9.9.4 | 9.6.0, 9.9.4 |

- With AGP 8.13.2 and Gradle 8.14.9, mutakt rejected mutation testing. The mutakt Android integration requires AGP 9 with built-in Kotlin.
- AGP 9.5.3 rejected Gradle 9.3.1. In that case, keep the Kotlin version and upgrade Gradle to 9.6.0 or newer.

[Kotlin's fully supported range](https://kotlinlang.org/docs/gradle-configure-project.html) ends at Gradle 9.7.0 and AGP 9.3.1 for Kotlin 2.4.21, and Gradle 9.8.1 and AGP 9.4.1 for Kotlin 2.5.0. For newer releases, refer to the specific combinations tested by mutakt.

## Quick start

This example targets **mutakt 0.2.2** with **Kotlin 2.4.21**. To use Kotlin 2.5.0, change only the Kotlin version and use Gradle 8.14 or newer. Before 0.2.2 is available on Maven Central, use a [local candidate](RELEASING.md#local-candidate-verification) or select mutakt 0.2.1 with Kotlin 2.4.21.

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
| An Android variant | Pin AGP 9 built-in Kotlin to 2.4.21 or 2.5.0 and keep `google()` and `mavenCentral()` in both repository blocks. `./gradlew :app:mutateDebug -Pmutakt=true` runs `testDebugUnitTest`. Open `app/build/mutakt/debug/report.tsv`. [Android example](examples/android/README.md) |

## Known limits

- mutakt tests mutations in Kotlin/JVM `main` sources and in Android application or library variants with local JVM tests. Kotlin Multiplatform and Android device or emulator tests are unsupported. See [Android checks and how to reproduce them](ANDROID.md#compatibility-verification).
- JUnit 5/6, Kotest, JUnit 4 and TestNG are supported. Test JVMs require Java 11 or newer, or Java 17 or newer for JUnit 6. The default `auto` mode uses Gradle when test task settings require it. To always use your test task, set `mutakt { testExecution.set("gradle") }`.
- Run `mutate` on its own. Concurrent builds, `clean` or changes to files your tests read can affect the result. Tests should clean up external resources they create, including databases and containers.

### Mutation operators

mutakt changes comparisons (`>=` → `>`), equality, Boolean logic, arithmetic and return values, and can remove calls that return `Unit`. To exclude a function, use `@Suppress("mutakt")`. To exclude a whole file, use `@file:Suppress("mutakt")`. Check `build/mutakt/catalog/scope.tsv` in the source module for skipped code (on Android, look under the variant).

A `smart_cast_skipped` entry marks a site where editing a condition or call could affect a Kotlin smart cast. Even an edit that compiles can select a different overload. Mutakt checks conservatively, so a smart cast elsewhere on the same value can also rule out a safe comparison. Mutakt skips these sites and excludes them from the score's denominator.

For example, in `while (name != null && seen.add(name)) { if (name == "root") break }`, the null check protects `seen.add(name)`. Mutakt keeps that check and the `&&` intact. When an `if` or `while` starts with a null check like this, Mutakt can flip a direct inner `if` comparison between the same unchanged local `String?` and a string literal.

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
