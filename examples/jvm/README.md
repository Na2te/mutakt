# Minimal Kotlin/JVM example

This project consumes mutakt by its published plugin marker and Maven artifacts. It has no dependency on the
mutakt source checkout. It requires a JDK 17 toolchain and Gradle 8.3 or newer. The default versions are
mutakt `0.2.2` and Kotlin `2.4.21`. Before 0.2.2 is available on Maven Central, add `-PmutaktVersion=0.2.1`
to both commands or use a [local candidate](../../RELEASING.md#local-candidate-verification).

Copy this directory into a separate project, add a Gradle wrapper, and run

```sh
./gradlew test jar
./gradlew mutate jar -Pmutakt=true
```

The report at `build/mutakt/report.tsv` contains four rows. The test kills `NegateComparison` and `FalseReturn`,
giving a score of 50%. Checking that `isAdult(18)` is true detects `ConditionalBoundary`. Checking that
`isAdult(17)` is false detects `TrueReturn`. The ordinary JAR contains the original implementation.

`-PmutaktVersion=VERSION` selects a different release. `mutaktRepository` is an optional maintainer override for
local candidate verification; ordinary installation uses public repositories only.
For Kotlin 2.5.0, use mutakt 0.2.2 with Gradle 8.14 or newer and add `-PkotlinVersion=2.5.0` to both commands.

To try a different Gradle version without changing your wrapper, run the following from the repository root
with Node.js 22 and JDK 17 available as a toolchain. The last argument selects Gradle. The check runs
`mutate jar` and verifies the compiler version, the four verdicts and the ordinary JAR.

```sh
node scripts/verify-compatibility.mjs central 0.2.1 2.4.21 8.3
./gradlew publishAllPublicationsToLocalRepository
node scripts/verify-compatibility.mjs build/repo 0.2.2-SNAPSHOT 2.5.0 8.14
```

Use JDK 17 to run Gradle 8.3. For newer Gradle versions use a [compatible JDK](https://docs.gradle.org/current/userguide/compatibility.html).
