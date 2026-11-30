# Kotlin comparison instrumentation benchmark

Run from the repository root with a JDK and Git. On Windows, the command for the five-fork measurement is

```powershell
.\gradlew.bat :compiler-plugin:benchmarkInstrumentation --max-workers=1 --args="5 512"
```

Use `./gradlew` on Unix. The arguments set the number of JVMs per case and the number of rounds per sample. The defaults are three JVMs and 512 rounds. In a shallow checkout, supply the previous runtime JAR as the third argument. The default comparison builds that JAR locally from commit `a83701f6f5cdd1749ce0ace32d7d802c7245f413`.

The task compiles the same Kotlin file in ordinary and instrumented modes using the repository's compiler plugin. Each instrumented JVM loads the same class files and its designated runtime JAR. The ordinary worker uses the Kotlin standard library alone. The emitted code calls the same gate with literal module and index arguments in both runtime measurements. [Kotlin fixture](Comparisons.kt)

`classify` contains six integer comparisons. One round visits 16,384 pseudorandom inputs from a fixed seed. The parent reads the boundary mutant ID for `value < pivot` from the emitted catalog. It compiles a separate source with the edit `value <= pivot` to calculate the expected active results. Every warmup and measured batch must produce the expected checksum. A different module with the same numeric index must produce the ordinary result.

Each worker times its first call separately. It then runs five warmups and nine timed batches. The task alternates case order across forks and prints every sample, the median within each fork and the median of those fork medians. Compilation, JVM launch and result printing occur outside the per-input timer.

## Measurements

Windows 11, Intel Core i7-13700HX, Zulu OpenJDK 21.0.13.1, Kotlin 2.4.21, Gradle 9.8.2, 128 MiB fixed worker heap, five JVMs per case and 8,388,608 calls per batch. The compiler emitted 13 mutants. The selected boundary was `:comparison#1`.

| Case | Previous ns/input | Updated ns/input | Previous first call (ms) | Updated first call (ms) | Batch checksum |
| --- | ---: | ---: | ---: | ---: | ---: |
| Ordinary Kotlin | 1.963 | 1.963 | 0.0012 | 0.0012 | 284861280 |
| Instrumented, no mutant | 3.630 | 2.363 | 1.307 | 7.112 | 284861280 |
| Same index in another module | 6.342 | 4.015 | 2.227 | 7.409 | 284861280 |
| Selected boundary | 8.767 | 3.257 | 1.741 | 8.080 | 284893660 |

A mutation runner normally starts a fresh JVM with one selection. The runtime can specialize the literal index and module at each gate until the first manual `setActiveMutant` call. The setter publishes the new selection, invalidates the switch point across threads, and subsequent changes use the volatile selector. [JVM switch-point behavior](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/invoke/SwitchPoint.html)

The first instrumented call in this fixture spent 5.2–6.3 ms more initializing the runtime. Dividing that extra time by the measured warmed saving gives approximate crossover points of 4.6 million inputs with no mutant, 2.2 million for a different module, and 1.2 million for the selected boundary. These estimates exclude tiered warmup. Each call here executes six comparisons. Short-lived tests, other code and other JVMs can have different results.

A separate five-fork comparison replaced the switch point with a volatile boolean set on the first manual change. Under the same load in that run, the previous runtime, the boolean version and the switch point took 5.709, 5.554 and 2.982 ns/input with no mutant. The boolean preserved the lower startup cost but retained almost all the cost of polling for a changed selection in this case.

## Costs in a JUnit mutation run

The direct runner at `a83701f` executed a single Jupiter test with the emitted `:comparison#1` catalog row, one worker, a 128 MiB fixed test heap and a 60-second timeout floor. The small test asserted that `classify(0, 0) == 38`. The larger test asserted that `batch(2048) == 1139445120L` over 33,554,432 inputs. The selected boundary returned 39 and 1139574640 respectively. Every run reported `KILLED` for the same test method after two active JVMs and three control JVMs.

| Workload | Previous active test (ms) | Updated active test (ms) | Previous control (ms) | Updated control (ms) | Previous whole run (s) | Updated whole run (s) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| One call | 5.69 | 7.00 | 5.01 | 6.81 | 15.26 | 15.12 |
| 33,554,432 inputs | 369.26 | 225.21 | 182.17 | 144.83 | 17.75 | 18.49 |

The test timings are medians across six active JVMs and nine controls per case. The whole-run medians cover three separate runner invocations, including classpath snapshots, launching five test JVMs, discovery and teardown. On this shared machine the shorter execution of the comparison-heavy test did not yield a consistent reduction in total runner time.
