# Android mutation testing

mutakt applies the same Kotlin mutation operators to Android and Kotlin/JVM code. On Android, AGP supplies
the variant's compiled classes, resources and **local JVM unit tests**, such as `testDebugUnitTest`.
This guide covers Android application and library modules with AGP's built-in Kotlin, which replaces the
separate `org.jetbrains.kotlin.android` plugin in this setup.
The [device-test design](#instrumentationdevice-execution-design) describes the planned emulator and device support.

## Local unit tests

Use AGP 9 with built-in Kotlin and Kotlin **2.4.21**. The compiler plugin requires this exact Kotlin version.
AGP supports overriding its Kotlin dependency in the root build:

```kotlin
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}
plugins {
    id("com.android.library") version "9.4.1" // or com.android.application
    id("io.github.na2te.mutakt") version "0.1.0"
}
```

The example installs the published `0.1.0`. Add `mavenCentral()` to both plugin and dependency repositories
and keep `google()` for AGP and Android dependencies. The sample's settings and build files show the complete setup.
[Android example](examples/android/README.md) · [AGP Kotlin version override](https://developer.android.com/build/releases/agp-9-0-0-release-notes#runtime-dependency-on-kotlin-gradle-plugin).

```sh
./gradlew mutateDebug -Pmutakt=true
./gradlew mutateFreeDebug -Pmutakt=true  # a free flavor, if the project has one
./gradlew mutate -Pmutakt=true           # all enabled local unit-test variants
```

Each variant writes `build/mutakt/<variant>/report.tsv`. In the sample, the original test passes.

| Sample result | KILLED | SURVIVED | Score |
|---|---|---|---|
| Published 0.1.0 | `NegateComparison` | `ConditionalBoundary` | 1 of 2 (50%) |
| Current checkout | `NegateComparison`, `FalseReturn` | `ConditionalBoundary`, `TrueReturn` | 2 of 4 (50%) |

The current checkout writes `mutants.tsv`, `scope.tsv` and their verification record `scope.sha256`
under `build/mutakt/<variant>/catalog/`. Gradle restores the three files together from the build cache.

`compileMutakt<Variant>Kotlin` recompiles the original variant's Kotlin sources, Java source references,
compiler options, compiler plugins and dependency classpath to `build/mutakt/<variant>/classes`. Generated
sources under the build directory are excluded from mutation. The original variant is compiled first so
oversized methods can fall back to their original bytecode. Kotlin unit-test compilation sees mutant classes
first, including `internal inline` functions; Java test compilation and the test JVM use the same order.

Ordinary APK/AAR compilation and runtime configurations are unchanged. The mutakt runtime is added to a
private compilation configuration and the local test classpath. It is not packaged into the APK/AAR. Mutation
catalogs and IDs include the variant, and different variants have separate reports and caches.
The current checkout separates the project path and variant with `::`. For example, the Android variant
`debug` in `:app` uses IDs such as `:app::debug#0`, and the JVM project `:app:debug` uses
`:app:debug#0`. A root Android project uses `::debug#0`. When replaying a mutant from an older
report for an Android subproject, use the ID in the newly generated catalog.

The default execution mode runs the AGP local test task for the baseline and for each mutant.
The current checkout also uses that task for the control runs and repeats that verify failures and timeouts.
This keeps JUnit 4, task hooks, native libraries, resources and framework-specific test setup under Gradle.
JUnit Platform suites can retain their existing Gradle configuration. Each run gets new workers, a private
temporary directory, and separate logs/results; process cleanup uses the same containment as JVM mutation
tests. The task's normal reports, AGP report aggregation and JaCoCo output are protected from mutant runs.
Application-owned databases, external services and arbitrary shared files still need cleanup in the tests'
own setup/teardown hooks. `mutakt { testExecution.set("gradle") }` forces this path; `auto` selects it on Android.

## Compatibility verification

The integration suite covers AGP **9.2.1** and **9.4.1**, Kotlin **2.4.21**, Gradle **9.8.2**, SDK platform **36**
and Java **17 or newer**. The 9.2.1 check explicitly runs with Java 17. It exercises mixed Kotlin/Java input,
generated BuildConfig access, internal inline functions, KILLED/SURVIVED reports, configuration-cache reuse,
and unchanged ordinary artifacts/reports. Other AGP or Gradle combinations are not certified by this matrix.

Run the Android checks with an Android SDK containing platform 36:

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
