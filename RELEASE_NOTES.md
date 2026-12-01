## Unreleased changes since 0.1.0

- Android subproject mutant IDs use `::` before the variant, such as `:app::debug#0`. Use the current catalog when replaying a mutant. A JVM project named `:app:debug` can now contribute its own mutants to the same aggregate report.
- Expression and statement suppression uses the compiler-resolved `kotlin.Suppress` arguments, including string constants and aliases.
- The default execution mode uses the Gradle test task for task-level test listeners. Modules containing only test helpers can contribute unjudged mutants when their test task permits zero discovered tests.
- Short circuits, constant branches and contradictory comparisons exclude independently unreachable mutants from the score and JVM method budget. The compiler tracks ordering between immutable primitive operands, including across nested branches and after a guard returns.
- Reachability follows calls returning `Nothing`, `try`/`finally` and labelled loop exits. Constant returns that fold to the replacement value drop their equivalent return mutant. Independently compiled nested methods keep their own mutation budget.
- Scores exclude the zero-return mutant for an immutable integer minus itself and boundary changes on integer comparisons where the operands cannot be equal.
- Unreachable branch bodies can also be identified from correlated Boolean conditions, exception paths and guarded writes to initialized local integers.
- Inactive suspend return mutants preserve the caller's continuation and boxed result. A selected return can still replace a value delivered after suspension. The scope file identifies return operands that require their enclosing inline or control-flow context.
- Large literal switches with repeated keys and source-written Boolean joins generate comparison code linear in the number of key occurrences.
- Mixed enum dispatch and synchronous suspend returns preserve anonymous class names from external inline functions. Runtime enum keys and nested switches keep independently selectable comparisons while preserving Kotlin's eager null failure.
- Restoring an oversized method verifies the generated members referenced by the original bytecode. A compatible nested lambda keeps its own mutants. A reference to a different generated member produces a compiler error.
- A method whose pre-optimization estimate exceeds the JVM limit keeps its mutants when Kotlin's optimizer and bytecode encoder confirm the method fits.
- Source paths containing a tab or line break produce a diagnostic when a published mutant needs that path in the TSV catalog.
- The runner checks catalog headers, IDs and source positions before judging. The runtime accepts the exact decimal ID emitted by the compiler.
- Module scores and aggregate reports check each verdict against the source point in its own task's catalog. Repeated IDs across suites still merge.
- Consumer tests can judge inline Kotlin code reached through test fixtures from the selected source project. The aggregate summary identifies unsupported projects on configuration cache reuse.
- Documentation JARs include the public files listed in `release-files.txt`. The release verifier checks for additional files under `docs/`, `examples/` and `keys/`.
- Kotlin `when` assigns grouped and repeated keys their own `NegateEquality` mutants. This includes integer, character and string switches, nullable keys, floating-point comparisons, and Kotlin or Java enum entries mixed with guards and runtime properties. Key evaluation preserves Kotlin's handling of hash collisions, `NaN`, signed zero and unexpected nulls.
- Enum entry constructor arguments, source-written Boolean operators in `when` guards and the keys above can introduce new mutants and shift later numeric IDs.
- Under Gradle execution, a Gradle timeout or lock wait that stops a run is never a verdict, and the `test` task's `timeout` bounds only the first run without mutants.

## 0.1.0

Initial release of mutakt, a Kotlin mutation testing tool.

- Opt-in mutation compilation for Kotlin/JVM, with ordinary JARs and distributions kept free of mutation code.
- Isolated test processes, baseline verification, killed/surviving/timed-out verdicts and a TSV report with failing tests.
- Gradle task execution for hooks, split test workers and native framework filters; direct JUnit Platform execution for simple suites.
- Configuration cache support, JaCoCo runtime compatibility and power-assert diagnostics.
- Android local JVM unit tests with AGP 9 built-in Kotlin, separate per-variant mutation outputs and ordinary APK/AAR isolation. Device instrumentation execution is not supported in this release.
- Kotlin 2.4.21; Gradle 8.3 and newer; Java 17 or newer for the build and Java 11 or newer for tests.

Install using the plugin ID `io.github.na2te.mutakt`, with Maven Central in plugin management and dependency
repositories. Run `./gradlew mutate -Pmutakt=true`. See the README for exact compatibility and limitations, and
`examples/jvm` for a minimal project that produces one killed and one surviving mutant.
