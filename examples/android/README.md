# Android local unit-test example

This library uses AGP 9.4.1 with built-in Kotlin 2.4.21, SDK 36 and JUnit 4. The local unit test checks
the generated `BuildConfig` and calls an internal inline Kotlin function that reads the age limit from Java.
The example uses mutakt `0.2.2` by default. Before 0.2.2 is available on Maven Central, add
`-PmutaktVersion=0.2.1` to both commands with Kotlin 2.4.21 or use a local candidate.

Use a compatible Gradle wrapper in this directory (9.6.0 or newer for the default AGP 9.4.1),
set `ANDROID_HOME` to your SDK, and run

```sh
./gradlew testDebugUnitTest bundleDebugAar
./gradlew mutateDebug bundleDebugAar -Pmutakt=true
```

In `build/mutakt/debug/report.tsv`, `NegateComparison` and `FalseReturn` are killed, while
`ConditionalBoundary` and `TrueReturn` survive. The score is 2 of 4 (50%).
The ordinary AAR under `build/outputs/aar` contains the original code.
`mutate` runs all enabled local unit-test variants. See the [Android guide](../../ANDROID.md#local-unit-tests).

For a local release candidate, build the repository described in the [release guide](../../RELEASING.md#local-candidate-verification).
Then add `"-PmutaktVersion=0.0.0-local"` and
`"-PmutaktRepository=file:///absolute/path/to/mutakt/build/release-repository"` to the example commands.
To use Kotlin 2.5.0 with mutakt 0.2.2, pass `-PkotlinVersion=2.5.0` to both commands.
You can change AGP with `-PagpVersion=9.5.3`. Check the [Gradle versions tested for each AGP release](../../README.md#android-local-unit-tests).
