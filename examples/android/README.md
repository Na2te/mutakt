# Android local unit-test example

This library uses AGP 9.4.1 with built-in Kotlin 2.4.21, SDK 36 and JUnit 4. The local unit test checks
the generated `BuildConfig` and calls an internal inline Kotlin function that reads the age limit from Java.
The example defaults to the published mutakt `0.1.0`.

Use a Gradle 9.8.2 wrapper in this directory, set `ANDROID_HOME` to your SDK, and run

```sh
./gradlew testDebugUnitTest bundleDebugAar
./gradlew mutateDebug bundleDebugAar -Pmutakt=true
```

In `build/mutakt/debug/report.tsv`, 0.1.0 reports one killed and one surviving comparison mutant.
The current checkout also generates two Boolean return mutants, with two killed and two surviving overall.
Both score 50%. The ordinary AAR under `build/outputs/aar` contains the original code.
`mutate` runs all enabled local unit-test variants. See the [Android guide](../../ANDROID.md#local-unit-tests).

To test a development build, maintainers can run the repository wrapper with `-p examples/android`,
`-PmutaktVersion=0.1.0-SNAPSHOT`, and `-PmutaktRepository=file:///absolute/path/to/mutakt/build/repo` after
`publishAllPublicationsToLocalRepository`.
Quote these `-P` arguments on PowerShell.
