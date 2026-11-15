# Minimal Kotlin/JVM example

This project consumes mutakt by its published plugin marker and Maven artifacts. It has no dependency on the
mutakt source checkout. It requires JDK 17 and Gradle 8.3 or newer. The first public release is still pending;
`mutaktVersion=0.1.0` is the intended initial release, not a claim of current availability.

After publication, copy this directory into a separate project, add a Gradle wrapper, and run:

```sh
./gradlew test jar
./gradlew mutate jar -Pmutakt=true
```

The report at `build/mutakt/report.tsv` contains `KILLED` and `SURVIVED` and the score is 50%. The ordinary JAR
contains the original implementation. Adding an assertion for `isAdult(18)` also kills the boundary mutant, and one that expects `false`, such as for `isAdult(17)`, kills the `TrueReturn` mutant.

`-PmutaktVersion=VERSION` selects a different release. `mutaktRepository` is an optional maintainer override for
local candidate verification; ordinary installation uses public repositories only.
