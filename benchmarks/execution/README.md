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

Selecting tests from baseline coverage alone would miss dependencies such as the state set by the first ordered method. The runner keeps the original test selection, fresh JVMs and verification controls. Direct JUnit execution reuses parameter-row positions when identifying failures. Gradle records distinct failures as events arrive and checks whether a passing or skipped test shares a failure's ID. Both modes limit each running-test checkpoint write to the bytes that may have changed.

If a time limit or a verification retry changes the number of attempts, the driver keeps the original report and reports the unmatched workload. It saves measurements after each complete pair with the same 13 attempts. A missing shutdown witness leaves the optional CPU and post-test measurements unavailable.

The comparison checks every report row including mutant ID, source path relative to its consumer, line and column, operator, verdict and every distinct failing ID. The four mutants must have the example's expected two kills and two survivors, a score of 50%, and the same test selection. Each killed mutant must name every failing parameter row. The fixture and individual Gradle logs, original reports and metadata live under `build/benchmarks/execution/`.

The output shows total `mutate` task time and milliseconds per judged mutant from the last test witness in the first baseline to task completion, divided by four. The per-mutant measure includes the initial mutant attempts, controls, verification, JVM lifecycle and reporting. `measurements.json` records each measured value and the per-build medians. Compare runs on the same host and JDK using the same row count and label length. Suites with few failures, short names or expensive application tests can show a different speedup.

A shutdown hook also reads the test JVM's CPU duration from `ProcessHandle` when the host provides it. The CPU metric sums all test JVMs after the original baseline and divides by four. Process CPU accumulates across threads and can exceed elapsed wall time. Gradle, the supervising runner and other processes contribute to wall time. In Gradle mode, the Gradle daemon handles test events outside the measured test JVM.

The suite markers and shutdown-hook marker also measure elapsed time within each test JVM from the end of the last test class to the shutdown hook. Direct JUnit execution produces the failure summary, normalizes failure IDs and writes the result during that interval. Its sum over the attempts after the baseline, divided by four, shows this part of per-mutant cost alongside the entire task.

## Measured runs

The measurements below used Windows 11, Gradle 9.8.2, Kotlin 2.4.21 and a Java 17 test JVM. Other builds ran on the same host. The reference was `a83701f`. The integrated candidate was the complete build at `bb00cef`, including runtime instrumentation, reporting and failure diagnostics. The runner-only candidate applied the two runner changes from `b827bd9` and `bb00cef` to the reference.

Values are medians in milliseconds, shown as reference → candidate. The whole task includes its original baseline. Wall time per mutant starts at the last test in that baseline. CPU and post-test time are summed over the remaining test JVMs and divided by the four judged mutants.

| Candidate, mode and fixture | Matched pairs | Whole task wall | Wall per mutant | Test JVM CPU per mutant | Post-test wall per mutant |
| --- | ---: | ---: | ---: | ---: | ---: |
| Integrated JUnit, 256 rows | 2 | 37,105.5 → 32,131 | 8,375.5 → 7,125 | — | — |
| Integrated JUnit, 8,000 rows | 3 | 85,044 → 78,093 | 19,964 → 18,072 | 44,249 → 43,487 | 3,102 → 953 |
| Integrated Gradle, 128 rows, first series | 2 | 513,904 → 542,748 | 125,115.5 → 131,912.5 | 10,549.5 → 10,778 | 41 → 40 |
| Integrated Gradle, 128 rows, repeat series | 3 | 535,678 → 613,897 | 130,266 → 147,970 | 11,296 → 11,585 | 43 → 48 |
| Runner-only JUnit, 2,000 rows, first label +4,096 chars | 3 | 48,530 → 47,216 | 11,268 → 10,789 | 24,030 → 22,944 | 543 → 414 |
| Runner-only JUnit, 8,000 rows | 2 | 90,921.5 → 84,668.5 | 21,244 → 19,595 | 44,453.5 → 44,300 | 2,622.5 → 914.5 |
| Runner-only Gradle, 1,000 rows, first label +2,048 chars | 2 | 858,389.5 → 785,435.5 | 209,895.5 → 190,999 | — | — |

Every measured pair in the table completed the same 13 full-suite attempts on each build. Both killed mutants named every failing row, both surviving mutants had no failing rows, and the score was 50%. All three ordered Jupiter steps ran in every attempt. On the integrated 8,000-row fixture the post-test interval fell by 69%, wall time per mutant by 9.5% and test JVM CPU by 1.7%. Individual whole-task times were 74,271 → 72,004, 85,044 → 78,093 and 110,154 → 88,863 ms. The 256-row run used an earlier revision of the driver that recorded only wall time.

The runner-only 2,000-row fixture had a long first label followed by short labels. The post-test median fell from 543 to 414 ms per mutant. Elapsed task times varied across pairs, including a second round of 48,530 ms for the reference and 70,038 ms for the candidate.

On the first two integrated 128-row Gradle pairs, whole-task times were 469,464 → 479,303 and 558,344 → 606,193 ms. The candidate used 5.4% more elapsed time per mutant when comparing the two build medians. The average interval between successive test JVM shutdown markers grew by 2.17 seconds after failing attempts and 1.99 seconds after passing or control attempts. Those intervals include Gradle cleanup, the next build and test execution.

A fresh pair of consumer directories repeated the same comparison three more times while the Windows regression suite ran. Wall time per mutant was 158,130 → 149,546, 130,266 → 127,481 and 114,334 → 147,970 ms. Across all five pairs the candidate was faster twice and slower three times. The changes within pairs were +1.80%, +8.48%, −5.43%, −2.14% and +29.42%, with a median increase of 1.80%. Each build ran all 13 nested Gradle invocations in every comparison, with identical verdicts and all 128 expected failure IDs on both killed mutants. Gradle wall time varied substantially between rounds.

A separate diagnostic run measured the Gradle test listeners on the same 128-row fixture. Listeners registered before and after mutakt timed the callbacks for all 131 test cases in each of the 13 invocations per build. In the six invocations with 128 failures, after-test callbacks took 167 → 251 ms on average per invocation. In the seven passing invocations, they took 144 → 103 ms. Gradle startup and build teardown fell outside these intervals.

The Gradle fixture ran the consumer's native `Test` task in a separate Gradle invocation for every attempt. Its two pairs had whole-task times of 879,956 → 956,162 and 836,823 → 614,709 ms. This series reused one consumer directory and used the wall-only observer. Its candidate contained `b827bd9`. The subsequent `bb00cef` runner change affects direct JUnit parameter identities.

One further runner-only 8,000-row round triggered the reference runner's timeout verification under its default relative deadline. A test JVM completed the full matrix and ordered steps and stopped before its shutdown marker. The extra control and repeat brought the reference to 15 attempts and 125,080 ms for the task. The candidate took 89,006 ms with 13 attempts. Both runs still produced identical verdicts and the same 8,000 stable failing IDs on each killed mutant. This pair is excluded from the timing medians. The missing shutdown marker also leaves its reference post-test time unavailable.
