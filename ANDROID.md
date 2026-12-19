# Android mutation testing

mutakt applies the same Kotlin mutation operators to Android and Kotlin/JVM code. On Android, AGP supplies
the variant's compiled classes, resources and **local JVM unit tests**, such as `testDebugUnitTest`.
This guide covers Android application and library modules with AGP's built-in Kotlin, which replaces the
separate `org.jetbrains.kotlin.android` plugin in this setup.
The [device-test design](#instrumentationdevice-execution-design) describes the planned emulator and device support.

## Local unit tests

Start with your project's AGP 9 version and enable built-in Kotlin.
**mutakt 0.2.2** accepts Kotlin **2.4.21** and **2.5.0**. Change the Kotlin classpath version below
to switch between them. mutakt selects the matching compiler plugin automatically. Before 0.2.2 is
available on Maven Central, use a [local candidate](RELEASING.md#local-candidate-verification) or
use 0.2.1 with Kotlin 2.4.21. Set AGP's Kotlin dependency in the root build.

```kotlin
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}
plugins {
    id("com.android.library") version "9.4.1" // or com.android.application
    id("io.github.na2te.mutakt") version "0.2.2"
}
```

Add `mavenCentral()` to both plugin and dependency repositories
and keep `google()` for AGP and Android dependencies. The sample's settings and build files show the complete setup.
[Android example](examples/android/README.md) · [AGP Kotlin version override](https://developer.android.com/build/releases/agp-9-0-0-release-notes#runtime-dependency-on-kotlin-gradle-plugin).

```sh
./gradlew mutateDebug -Pmutakt=true
./gradlew mutateFreeDebug -Pmutakt=true  # a free flavor, if the project has one
./gradlew mutate -Pmutakt=true           # all enabled local unit-test variants
```

Each variant writes `build/mutakt/<variant>/report.tsv`. The sample test passes on the original code and kills
`NegateComparison` and `FalseReturn`. The other two mutants, `ConditionalBoundary` and `TrueReturn`, survive.
The score is 2 of 4 (50%).

The compiler writes `mutants.tsv`, `scope.tsv` and their verification record `scope.sha256`
under `build/mutakt/<variant>/catalog/`. Gradle restores the three files together from the build cache.

`compileMutakt<Variant>Kotlin` recompiles the original variant's Kotlin sources, Java source references,
compiler options, compiler plugins and dependency classpath to `build/mutakt/<variant>/classes`. Generated
sources under the build directory are excluded from mutation. The original variant is compiled first so
oversized methods can fall back to their original bytecode. Kotlin unit-test compilation sees mutant classes
first, including `internal inline` functions; Java test compilation and the test JVM use the same order.

Ordinary APK/AAR compilation and runtime configurations are unchanged. The mutakt runtime is added to a
private compilation configuration and the local test classpath. It is not packaged into the APK/AAR. Mutation
catalogs and IDs include the variant, and different variants have separate reports and caches.
The ID separates the project path and variant with `::`. For example, the Android variant
`debug` in `:app` uses IDs such as `:app::debug#0`, and the JVM project `:app:debug` uses
`:app:debug#0`. A root Android project uses `::debug#0`. To replay a mutant, copy its ID from the catalog for that build.

The default execution mode runs the AGP local test task for the baseline, each mutant, and the control
runs and repeats that verify failures and timeouts.
This keeps JUnit 4, task hooks, native libraries, resources and framework-specific test setup under Gradle.
JUnit Platform suites can retain their existing Gradle configuration. Each run gets new workers, a private
temporary directory, and separate logs/results; process cleanup uses the same containment as JVM mutation
tests. The task's normal reports, AGP report aggregation and JaCoCo output are protected from mutant runs.
Application-owned databases, external services and arbitrary shared files still need cleanup in the tests'
own setup/teardown hooks. `mutakt { testExecution.set("gradle") }` forces this path; `auto` selects it on Android.

## Compatibility verification

The [tested combinations](README.md#android-local-unit-tests) list the Gradle versions that passed for
each AGP release on Windows 11, JDK 21 and SDK 36. Earlier checks of mutakt 0.2.1 also passed with
AGP 9.2.1 and 9.4.1 on Gradle 9.8.2. To keep Gradle and AGP unchanged when switching Kotlin versions,
try Gradle 9.6.0 with AGP 9.2.1 or 9.3.1. Both pairs fall within [Kotlin's fully supported range](https://kotlinlang.org/docs/gradle-configure-project.html).

Two constraints came up in the checks at the lower end of the range.

- With Kotlin 2.4.21, Gradle 8.14.9 and AGP 8.13.2, mutakt rejected mutation testing because it requires AGP 9 with built-in Kotlin.
- With Kotlin 2.5.0 and AGP 9.5.3, AGP rejected Gradle 9.3.1 during configuration. Use Gradle 9.6.0 or newer. Check [the minimum for each AGP series](https://developer.android.com/build/releases/about-agp#updating-gradle) and [Gradle's JDK requirements](https://docs.gradle.org/current/userguide/compatibility.html).

The direct check compiles the mixed Kotlin/Java library, activates each of four mutants in a local unit
test and inspects the ordinary AAR. It passed for 8 combinations on mutakt 0.2.1.

For the local 0.2.2 candidate we ran both the direct check and `mutateDebug bundleDebugAar` on all
18 Gradle and AGP pairs in the last column of the [compatibility table](README.md#android-local-unit-tests).
Each pair passed with Kotlin 2.4.21 and 2.5.0. All 36 reports had the same four verdicts.

| Verdict | Operators |
|---|---|
| KILLED | `NegateComparison`, `FalseReturn` |
| SURVIVED | `ConditionalBoundary`, `TrueReturn` |

Both checks verified that the instrumented class contained mutation gates and the class in the ordinary
AAR did not. These results cover the listed versions and local unit tests. Device tests, release
shrinking and other patch versions were outside the scope of these checks.

### Reproducing a check

From the repository root, use Node.js 22, a JDK supported by your Gradle version and Android SDK platform 36.
Set `ANDROID_HOME` and `JAVA_HOME`. Each command uses a fresh example and its own wrapper under `build/compatibility`.
The checkout's wrapper stays unchanged.

```sh
node scripts/verify-compatibility.mjs central 0.2.1 2.4.21 9.6.0 9.3.1
./gradlew publishAllPublicationsToLocalRepository
node scripts/verify-compatibility.mjs build/repo 0.2.2-SNAPSHOT 2.5.0 9.6.0 9.4.1
node scripts/verify-compatibility.mjs build/repo 0.2.2-SNAPSHOT 2.5.0 9.6.0 9.4.1 --full
```

The commands without `--full` run `testDebugUnitTest` with the compiler plugin enabled. They check the original
result and all four mutations of the inline call at ages 17, 18 and 30, including the Java dependency and
generated `BuildConfig`. Adding `--full` runs `mutateDebug` with the original example tests and verifies the
report. Both modes build the ordinary AAR and check that only the separate mutation classes contain mutation calls.

The Android integration suite also exercises cache reuse, application flavors, APK isolation and preservation of ordinary test reports. Run it with SDK platform 36 installed.

```sh
./gradlew :gradle-plugin:test -PandroidTests=true --tests dev.mutakt.gradle.AndroidMutationTest
```

`ANDROID_HOME` or `ANDROID_SDK_ROOT` must identify the SDK. The ordinary JVM test suite excludes the `android`
tag; CI has a separate Android job that installs the SDK platform and runs these checks. Robolectric suites
retain their original Gradle configuration, but a Robolectric version matrix is not claimed by these tests.

## Instrumentation/device execution design

Device mutation execution is planned. `connectedAndroidTest` and managed-device tasks build ordinary APKs.
The local `mutate<Variant>` task runs on the host JVM. Implementation is tracked in
[Android device instrumentation support](https://github.com/Na2te/mutakt/issues/178).

An implementation must satisfy all of these steps before device support is advertised:

1. Create a dedicated mutation APK variant with its own application ID and output directory. Feed the separate
   mutant classes and runtime to that variant's D8 pipeline. Keep ordinary APK/AAR variants unchanged and
   disable shrinking until a fixture demonstrates that R8 preserves every selection branch.
2. Install the mutation APK and a dedicated instrumentation APK once per session. Run the baseline and every
   mutant against the same APK hashes. Select exactly one device by serial and serialize work per device.
3. Pass the mutant ID as an instrumentation argument. A dedicated runner must set `MutantSwitch` before any
   mutable application/test code runs. Application constructors, static initialization, providers and secondary
   app processes need explicit lifecycle fixtures; a late `@Before` call is insufficient. Unsupported early or
   remote-process code must fail with a clear diagnostic, never silently run without its selected mutant.
4. Start a fresh app/instrumentation process for every run. On a disposable managed emulator, restore a clean
   snapshot or clear data for the dedicated mutation packages, stop their processes and recreate fixture data.
   Do not clear an ordinary app's data. Account for preferences, databases, files, services, jobs and permissions;
   external network state still belongs to fixture setup/teardown. No concurrent runs may share that device.
5. Consume structured instrumentation status plus an explicit completion record containing session ID,
   mutant ID, APK hashes, test count and failed test IDs. Device disconnects, install/start failures, mismatched
   IDs and missing completion records are infrastructure errors, not SURVIVED results. A failed baseline aborts
   mutation judging. Preserve per-run logcat and active-test checkpoints for crashes/timeouts.
6. Enforce host and device deadlines. Force-stop the dedicated packages when a run exceeds its deadline,
   recover the emulator, and distinguish a test timeout/crash from an unavailable device. Verify cleanup after
   process death and cancellation. Generate the same TSV verdict format as the JVM path only after those checks.

Device release acceptance requires one emulator sample with baseline, KILLED, SURVIVED and a report from the
same APK, plus tests for app startup mutation, stale state, process death, cancellation and device loss. The
current local unit-test sample is not evidence of device support.
