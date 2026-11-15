# Android local unit-test example

This library uses AGP 9.4.1 with built-in Kotlin 2.4.21, SDK 36 and JUnit 4. It calls an internal inline Kotlin
function that references Java code and generated BuildConfig. The comparison and the Boolean return produce KILLED and
SURVIVED mutants, for a 50% score. See [Android support](../../ANDROID.md) for the exact support matrix and
the separate device-test design.

After the first public release, use a Gradle 9.8.2 wrapper in this directory, set `ANDROID_HOME`, and run:

```sh
./gradlew testDebugUnitTest bundleDebugAar
./gradlew mutateDebug bundleDebugAar -Pmutakt=true
```

The report is `build/mutakt/debug/report.tsv`. The normal AAR under `build/outputs/aar` retains the original
code and does not contain the mutation runtime. `mutate` runs all enabled local unit-test variants.

Before publication, maintainers can run the repository wrapper with `-p examples/android`,
`-PmutaktVersion=0.1.0-SNAPSHOT`, and `-PmutaktRepository=file:///absolute/path/to/mutakt/build/repo` after
`publishAllPublicationsToLocalRepository`. That checks locally published candidates, not public installation.
Quote these `-P` arguments on PowerShell.
