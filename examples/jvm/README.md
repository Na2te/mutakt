# Minimal Kotlin/JVM example

This project consumes mutakt by its published plugin marker and Maven artifacts. It has no dependency on the
mutakt source checkout. It requires JDK 17 and Gradle 8.3 or newer and uses mutakt `0.2.0` by default.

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
