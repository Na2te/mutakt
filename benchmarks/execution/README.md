# Full-suite mutation execution benchmark

This benchmark runs the published plugin's `mutate` task using the repository's Kotlin/JVM example source, JDK 17 and Gradle wrapper. The reference and candidate use identical consumer sources in separate project and build directories. Each gets a warm-up. Subsequent rounds alternate their order. Each invocation has one mutation worker and uses the default two failure repeats.

Publish the reference checkout to its own build directory. Commit `a83701f` supplies the reference artifact for the execution-cost changes and the fixture's four expected mutants.

```sh
./gradlew publishAllPublicationsToLocalRepository -PreleaseVersion=0.1.0-bench-base -PunsignedRelease=true
```

In the candidate checkout, publish a distinct local version and run the comparison. Replace the first repository path with the reference checkout's local repository.

```sh
./gradlew publishAllPublicationsToLocalRepository -PreleaseVersion=0.1.0-bench-final -PunsignedRelease=true
node benchmarks/execution/run.mjs ../mutakt-base/build/repo 0.1.0-bench-base build/repo 0.1.0-bench-final --mode junit
node benchmarks/execution/run.mjs ../mutakt-base/build/repo 0.1.0-bench-base build/repo 0.1.0-bench-final --mode gradle
```

`--samples N` sets the number of measured rounds per build (default 3). `--rows N` sets the number of JUnit 4 parameterized age cases (default 2,000). `--label-length N` adds N ASCII characters to the first row's display name (default 0). A long first name exercises the cost of clearing the on-disk checkpoint as shorter tests finish. `--offline` uses locally cached Gradle dependencies. On Windows, use `gradlew.bat` and quote each `-PreleaseVersion=...` argument.

The fixture also runs an ordered Jupiter method followed by two dynamically generated tests that depend on its state. One always-failing test carries an excluded tag. Each test JVM records which parameter rows and ordered steps completed under its run ID. The benchmark checks all 13 attempts, including the original baseline and both controls around the repeats for each killed mutant. Each attempt must complete every selected case. In Gradle mode the default three rounds and warm-ups launch 104 nested builds across the two artifacts.

If a time limit or a verification retry changes the number of attempts, the driver keeps the original report and reports the unmatched workload. It saves measurements after each complete pair with the same 13 attempts. A missing shutdown witness leaves the optional CPU and post-test measurements unavailable.

The comparison checks every report row including mutant ID, source path relative to its consumer, line and column, operator, verdict and every distinct failing ID. The four mutants must have the example's expected two kills and two survivors, a score of 50%, and the same test selection. Each killed mutant must name every failing parameter row. The fixture and individual Gradle logs, original reports and metadata live under `build/benchmarks/execution/`.

The output shows total `mutate` task time and milliseconds per judged mutant from the last test witness in the first baseline to task completion, divided by four. The per-mutant measure includes the initial mutant attempts, controls, verification, JVM lifecycle and reporting. `measurements.json` records each measured value and the per-build medians. Compare runs on the same host and JDK using the same row count and label length. Suites with few failures, short names or expensive application tests can show a different speedup.

A shutdown hook also reads the test JVM's CPU duration from `ProcessHandle` when the host provides it. The CPU metric sums all test JVMs after the original baseline and divides by four. Process CPU accumulates across threads and can exceed elapsed wall time. Gradle, the supervising runner and other processes contribute to wall time. In Gradle mode, the Gradle daemon handles test events outside the measured test JVM.

The suite markers and shutdown-hook marker also measure elapsed time within each test JVM from the end of the last test class to the shutdown hook. Direct JUnit execution produces the failure summary, normalizes failure IDs and writes the result during that interval. Its sum over the attempts after the baseline, divided by four, shows this part of per-mutant cost alongside the entire task.
