## mutakt 0.2.2

- Use Kotlin 2.4.21 or 2.5.0 with the same `io.github.na2te.mutakt` plugin ID. mutakt selects the matching compiler plugin for Kotlin/JVM and Android local unit tests. Other Kotlin patch versions remain unsupported.
- Kotlin/JVM requires Gradle 8.3 or newer with Kotlin 2.4.21, or 8.14 or newer with Kotlin 2.5.0. Android requires AGP 9 with built-in Kotlin. Gradle 9.6.0 with AGP 9.2.1 or 9.3.1 passed with both Kotlin versions.
- Kotlin smart casts can change which overload a source edit calls. mutakt records unsafe mutation sites in `scope.tsv` and excludes them from the score. This can change the mutant count and score for the same source.
- Kotlin 2.5.0 could report extra `RemoveUnitCall` mutants for compiler-generated calls behind references such as `items.forEach(::send)`. mutakt now skips those calls and still checks expressions you write in a bound receiver such as `sink(!flag)::send`.
- mutakt now skips redundant `NullReturn` mutants for casts of `null` and values of type `Nothing?`, including nested casts. Casts that can return a non-null value still get a mutant.
- When evaluating an operand exits early, mutakt no longer treats the unfinished operation as a possible write or an additional source of exceptions. This removes unreachable mutants while keeping exceptions raised by the operand itself.
- mutakt now omits unreachable mutations in exception handlers when the only apparent way to reach them is overflow in built-in integer addition, subtraction or multiplication. It still tracks exceptions from operand evaluation, division, remainder and overloaded operators.
- When a method exceeds the JVM size limit, mutakt checks inherited synthetic methods and fields before reusing the original bytecode. It stops compilation if the restored code could call a different implementation or read a different generated field.
- JUnit Vintage failure verification now distinguishes runners that use standard parameter rows from custom runners that change how tests are identified.
- Truncation in `run-metadata.tsv` now keeps UTF-16 surrogate pairs intact at the length limit.
- The runner preserves a test's temporary files if the recorded process ID is damaged. Previously, another run could delete the active directory during cleanup.
- The runner rejects a test result if it cannot terminate the POSIX process group or the supervisor fails to exit, even if the test already wrote a result.
- On Windows, if assigning the supervisor to a job fails, the runner still stops the supervisor when job cleanup fails and reports both errors.
- Test discovery now checks multi-release JARs against the runner JVM's version and ignores directories named like class files. The runner also retries the classpath copy when an empty resource directory appears or disappears during copying.
- Truncated failure logs preserve complete characters at the cutoff even when you specify the log encoding.
- When a JUnit 4 or TestNG module descriptor is unreadable, the diagnostic identifies whether the library or its JUnit Platform adapter is affected. A failed cleanup also preserves the original classpath validation error.

See the [compatibility tables](README.md#compatibility), [한국어 사용 가이드](README.ko.md) and [Android verification guide](ANDROID.md#compatibility-verification). [Previous release](https://github.com/Na2te/mutakt/releases/tag/v0.2.1)
