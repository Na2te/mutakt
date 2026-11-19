# Minimal Kotlin/JVM example

This project consumes mutakt by its published plugin marker and Maven artifacts. It has no dependency on the
mutakt source checkout. It requires JDK 17 and Gradle 8.3 or newer and defaults to the published `0.1.0`.

Copy this directory into a separate project, add a Gradle wrapper, and run

```sh
./gradlew test jar
./gradlew mutate jar -Pmutakt=true
```

With 0.1.0 the report at `build/mutakt/report.tsv` contains two rows, one `KILLED` and one `SURVIVED`.
The development version generates four rows, with two of each verdict. Both score 50%. An assertion for
`isAdult(18)` detects `ConditionalBoundary`. In the development version, checking that `isAdult(17)` is false
also detects `TrueReturn`. The ordinary JAR contains the original implementation.

`-PmutaktVersion=VERSION` selects a different release. `mutaktRepository` is an optional maintainer override for
local candidate verification; ordinary installation uses public repositories only.
