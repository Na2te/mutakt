# mutakt

Mutation testing for Kotlin, built as a Kotlin compiler plugin.

Mutation testing changes one operation in your code, such as `>=` to `>`, and runs your tests.
A confirmed test failure *kills* the mutant. It *survives* when the tests finish without detecting the change.
A test can execute the changed line and still miss it if the inputs give the same answer with both operators.

mutakt works on Kotlin's intermediate representation before the compiler lowers it to JVM code.
It can select source comparisons and skip comparisons introduced by the compiler. All mutants
are compiled into one build ("mutant schemata"). A boundary mutation of `a >= b` looks like this.

```kotlin
if (isGeneratedMutantActive(":app", 17)) a > b else a >= b
```

A runner switches the active mutant between test runs, so there is no
recompilation per mutant.

## Status

mutakt supports Kotlin **2.4.21** for Kotlin/JVM modules and Android local JVM unit tests with AGP 9
built-in Kotlin. Android uses the same mutation operators and runs the variant's Gradle test task.
Device instrumentation and Kotlin Multiplatform are planned. [Android setup](ANDROID.md) · [Roadmap](https://github.com/Na2te/mutakt/issues/189)

**Published 0.1.0.** The installation example below uses the plugin marker and artifacts from Maven Central.
For its operators, verdicts and configuration, see the [0.1.0 guide](https://github.com/Na2te/mutakt/blob/v0.1.0/README.md).

**Current checkout.** The reference below includes changes since 0.1.0, such as failure verification,
cross-project testing with `targetProject`, `mutateAggregate` and per-task run metadata. For example,
0.1.0 counted a mutant JVM that exited without results as `KILLED`. This checkout records `CRASHED`
and withholds the score. See the [release notes](RELEASE_NOTES.md) and [local installation steps](RELEASING.md#local-candidate-verification).

## Usage

You need a Kotlin/JVM module with tests, and Gradle 8.3 or newer running on Java 17
or newer ([compatibility](#compatibility)).

**1. Add `mavenCentral()`** to both repository blocks of `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        mavenCentral()  // the Gradle plugin and its marker
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
```

If your build declares dependency repositories in its build files, add the second `mavenCentral()` there.

**2. Apply the plugin:**

```kotlin
plugins {
    kotlin("jvm") version "2.4.21"
    id("io.github.na2te.mutakt") version "0.1.0"
}

dependencies {  // your usual JUnit setup
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }
```

**3. Run the mutation tests**

```
./gradlew mutate -Pmutakt=true
```

The published [JVM example](examples/jvm/README.md) prints this summary with 0.1.0.

```
> Task :mutate
mutakt: judging 2 mutants; the tests run once without mutants, then once per mutant
mutakt: judged 1 of 2 mutants
mutakt: judged 2 of 2 mutants

> Task :mutateSummary
mutakt: 2 mutants, 1 survived, score 50%
  survived  src/main/kotlin/Age.kt:1:25  ConditionalBoundary
mutakt: report at file:/home/me/app/build/mutakt/report.tsv
```

`Age.kt` holds `fun isAdult(age: Int) = age >= 18`, and the only test checks `isAdult(30)`. In 0.1.0
the survivor changes `>=` to `>`. A test for `isAdult(18)` detects it. The development version also
generates two return-value mutants. Two of its four mutants survive until the suite checks both 18 and 17.
For a serial direct JUnit run with stable passes and test failures, the current checkout takes about
(mutants + 1 + (failureRepeats + 2) × initially failing mutants) × (time of the test suite + JVM startup time).
Each initially failing mutant is repeated `failureRepeats` times (default 2) between two control runs without
mutations ([flaky tests](#flaky-tests)).

Two benchmarks in the source checkout measure different parts of this cost. `./gradlew :compiler-plugin:benchmarkInstrumentation`
times the first call and warmed Kotlin comparisons in fresh JVMs. `benchmarks/execution/run.mjs` times complete
mutation runs against two local builds and checks their report rows, test IDs and invocation counts. The fixtures
and reproduction commands are under `benchmarks/instrumentation` and `benchmarks/execution`.

Only builds with `-Pmutakt=true` compile mutants in. `compileMutaktKotlin` writes separate test-only classes;
ordinary `compileKotlin`, JARs and distributions keep the original code. See [artifact isolation](#artifact-isolation).

For unreleased development, run `./gradlew publishToMavenLocal` in a mutakt checkout, add `mavenLocal()` to
both repository blocks, and use `0.1.0-SNAPSHOT`. Including the checkout with `includeBuild` does not work.

### Multi-module builds

Apply the plugin to every module you want mutated, and declare both plugins in the root build file:

```kotlin
plugins {  // root build.gradle.kts; modules then apply kotlin("jvm") and id("io.github.na2te.mutakt")
    kotlin("jvm") version "2.4.21" apply false
    id("io.github.na2te.mutakt") version "0.1.0" apply false
}
```

To apply mutakt from a convention plugin in `build-logic` or `buildSrc`, give that build `mavenCentral()` and
`implementation("io.github.na2te:mutakt-gradle-plugin:0.1.0")`.

`./gradlew mutate -Pmutakt=true` at the root runs the `mutate` task of every module, one module at a time.

By default each module judges its mutants with its own tests. A module without test classes leaves its
mutants unjudged. A module containing only test helpers also leaves them unjudged when its Gradle test task
permits zero discovered tests. If tests are discovered and all are skipped or aborted, the baseline fails.
Use [targetProject](#testing-a-dependency-module) to judge dependency code with consumer
tests, and [mutateAggregate](#aggregate-reports) for a unique-mutant score across registered tasks.

- If mutakt cannot see the Kotlin Gradle plugin, the build stops with `mutakt cannot see the Kotlin Gradle plugin
  from project ':app'`. Declare the Kotlin plugin next to mutakt or in the root build file, as above.
- A module that applies mutakt without `kotlin("jvm")` or a supported Android plugin (Kotlin Multiplatform or plain Java, for example
  through `subprojects {}`) builds as usual, without mutants or a `mutate` task. With `-Pmutakt=true` it prints
  `mutakt: project ':x' is not mutated because this module is neither Kotlin/JVM nor a supported Android application/library`.

### Testing a dependency module

In the current checkout, configure `targetProject` in the **test project** to judge a dependency's mutations.
For example, to test `:core` with the suite in `:app`, add this to `app/build.gradle.kts`.

```kotlin
mutakt {
    targetProject.set(":core")
}
```

Run `./gradlew :app:mutate -Pmutakt=true`. Both projects must apply Kotlin/JVM and mutakt, and `:core` must be
a direct test runtime project dependency of `:app`. Use an absolute project path in the same build. The source
project can have no tests or JUnit dependency: this run uses the consumer's tests and test settings in both
direct JUnit and Gradle execution modes.

The report is `app/build/mutakt/report.tsv`, with mutant IDs and source locations from `:core`. Only that
target's mutants are judged by this task; use `mutateAggregate` to merge reports across tasks. Leave `targetProject`
unset to judge the test project's own mutants. Each test project can select one target at a time.

The source's mutant classes are placed ahead of ordinary dependency classes for consumer tests and for the
consumer's test-only main compilation, so inline dependency code can also be mutated. A consumer that uses
`testFixtures(project(":core"))` loads test-only copies of the fixture classes from the selected source project.
This also covers inline functions copied from a fixture into the consumer's tests. Ordinary JARs and
production compilations keep the original classes. Included-build targets, transitive-only dependencies,
Android sources and Kotlin Multiplatform sources are not supported by this selection.

## Reading the results

| Verdict | When | Caught |
|---|---|---|
| `KILLED` | The same test failures in every one of `failureRepeats` isolated repeats run back to back, with passing control runs without mutants before and after | yes |
| `TIMED_OUT` | The run did not finish; repeated alone between runs without mutants, in two rounds in a row, it again did not finish and ran at least 4 × as long as the run without mutants after it ([time limits](#time-limits)) | yes |
| `SURVIVED` | No test failed. Tests skipped or aborted under the mutant do not count | no |
| `CRASHED` | The JVM ended without results; the exit code alone cannot establish whether the mutant or the execution environment caused it | unresolved |
| `UNSTABLE` | Failure verification disagreed with the first run, or a control run failed and later recovered | unresolved |

The **score** is caught mutants × 100 / all mutants, rounded down. If any result is unresolved, the summary says
`score unavailable` instead of publishing a percentage. Unresolved rows stay in the report; they are not removed
from the denominator to inflate the score. The summary lists the survivors. If mutants
timed out, its first line says so (`, 2 timed out (counted as killed)`) and they are listed after the survivors.

A location is `<path from the module directory>:<line>:<column>`, counted from 1. A comparison, arithmetic, `==`,
`&&` or `||` mutant points at its operator token, so `y * x + 1` gives `*` and `+` different columns and a comparison
at the end of a multi-line call chain shows the operator's line. Other mutants point at the start of their
expression, a call at its name. Mutant IDs do not depend on locations. Earlier mutakt versions pointed operators
at their left operand, so a catalog from an older version can show another column, or line, for the same ID.

`build/mutakt/report.tsv` has one row per mutant, no header, and six fixed tab-separated columns:

| id | operator | file | line | verdict | column |
|---|---|---|---|---|---|
| `:app#3` | `NegateComparison` | absolute path | `12` | `KILLED` | `9` |

Following columns name the failing tests: the JUnit unique ID in direct mode, or `class#name` as Gradle reports
the test with Gradle execution, prefixed by the names of the suites and containers above its class
(`AlphaSuite > JUnit Jupiter > identity(String) > SharedTest#identity(String)[1]`, `Alpha > Models#round trip` for a
Kotest context), so the same test under two suites or contexts is two tests. These identities are what a repeat
compares (see [Flaky tests](#flaky-tests)), so
they leave out display names, which may print a lambda address, a random value or a time and differ between runs.
A parameterized or dynamic test is identified by its position (`[test-template-invocation:#1]`, `each(int)[1]`).
In direct mode a JUnit 4 `Parameterized` parameter set, whose unique ID carries its name, is identified by its
position too (`[test:%5B#0%5D]`), also inside a JUnit 4 `Suite`. With Gradle execution Gradle names a JUnit 4
`Parameterized` test after its
parameters (`check[name]`), so a `name` pattern that prints a changing value makes a certain kill `UNSTABLE`; use
`{index}` or a stable `toString`. In direct mode the TestNG engine numbers invocations in the order they start
(`[invoc:0]`). That is the data row order when a method's invocations run on one thread; when they run on several
threads (a `parallel = true` DataProvider, `threadPoolSize`) the row is identified by its parameter values instead
(`[row:Alpha]`), so a `toString` that prints a changing value makes a certain kill `UNSTABLE`. A failure that cannot be
told apart from another test in the same run (parallel rows with equal values, or two Gradle tests with the same
identity and different results) is prefixed `no stable identity:` and its mutant is `UNSTABLE` without repeats.
Tabs, line breaks and backslashes inside a name are escaped as `\t`, `\n`, `\r`
and `\\`. After a crash or timeout, entries prefixed `running at last checkpoint:` identify the tests last observed
running, with their display names; they are diagnostic candidates, not proof that a particular test caused the JVM
to stop. The list is updated in place as each test starts and ends, so it survives a JVM that halts or is stopped
at the limit. An exit before test execution can leave those columns empty.

An ID contains the source module path and a numeric index. Android variant IDs in this checkout also include
the variant, for example `:app::debug#0`. In module paths, `%` and characters outside printable ASCII
become `%` and four hex digits (`:café` → `:caf%00E9`). See the [Android ID examples](ANDROID.md#local-unit-tests).

### Run metadata

Each `mutate` run that finishes also writes `build/mutakt/run-metadata.tsv` (`build/mutakt/<variant>/` for Android)
beside `report.tsv`, which keeps its format. It has a `key` / `value` header and one row per fact:

- `status` (`completed`, or `not_judged` when nothing could be judged), `execution_mode` (`junit` or `gradle`, the
  mode actually used), `test_task_enabled`, `test_java_version`.
- Settings that shaped the run: requested and effective parallel runs, test JVMs per run, process budget, test
  timeout and test filter arguments. The snapshot gives the requested execution mode, configured test timeout,
  parallel forks, `forkEvery`, timeout floor override and snapshot byte/file limits. It counts configured Gradle
  method-filter patterns separately from ignored ones (zero with Gradle execution). User-supplied environment
  exclusion patterns are counted without recording their names or values.
- `timeout_rule` (`relative-1`: the timeout verification described under [time limits](#time-limits)) and
  `failure_repeats` (see [flaky tests](#flaky-tests)).
- `failure_log` gives the project-relative location of the [assertion failure log](#assertion-failure-log),
  `external` for a custom path outside the project, or `none` when the run produced no assertion records.
  `failure_log_policy`, `diagnostic_bytes_per_attempt`, `failure_log_max_bytes` and `crash_log_max_files` record its retention policy.
- Scope: `test_class_count` with at most 20 `test_classes`, and `source_files_with_mutants` from the catalog.
- Report/catalog relationship: project-relative `catalog` and `report` paths, `catalog_mutants`, `report_rows`,
  `unjudged_mutants`, `verdicts`, `unresolved`, `score` and `score_unavailable_reason`.

- `operators_in_catalog` counts mutants by operator. `operator_contract` lists every active compiler operator.
  The summary shows included, excluded and file-suppressed source counts, separately suppressed declarations (counting
  suppressed expressions), size-limited declarations, restored JVM methods and partial mutants with their verdicts. `compiler_skipped_code`
  lists `size_limit` and `bytecode_fallback`, plus `suspend_return`, `dispatch_skipped` and `smart_cast_skipped` when the compiler recorded
  at least one row of that kind; each of those also has its own entry with the count. Without such rows the value is
  unchanged, and an unverified scope reports all of them as `unknown`. The compiler counts a
  suppressed file once. `source_coverage` stays `unknown` because the runner does not measure executed source lines.
- `compiler_scope` records whether the compiler files match the selected module and variant. Missing, legacy or
  inconsistent scope files produce `unknown` with a reason for the affected facts. The judged report still determines
  the score. Metadata also records `excluded_roots`, `variant`, `target_project`, `os_name`, `native_encoding` and `log_charset`.
  The console summary names the test task, the project whose sources it mutated and the Android variant (`none` for JVM).
  For a verified compiler scope, `scope_file` gives the source-project-relative path to the file-by-file evidence.
  The summary also prints the recorded test Java version, host OS, execution mode, native encoding and log charset setting.
  Completed reports repeat warnings about ignored Gradle test settings and concurrent mutation runs when reused.
  An older record with a missing field shows `unknown` for that field.

`score` is `unavailable` with a reason when nothing was judged (`not judged: …`), the catalog has no mutation
points, results are unresolved, or catalog mutants have no report row. No mutants is never reported as 100%
coverage; the score only covers the catalog's mutants. Facts mutakt cannot determine accurately are `unknown`, for
example the timeout under Gradle execution. A run that fails or is cancelled leaves no metadata, like the report.

Bounded output policy: values are cut at 300 characters and the file stays a few KiB. Environment variables,
system properties, JVM arguments, command lines and test output are never recorded. Paths inside the project are
relative; a path outside it (another drive, a custom report location above the project) is written as `external`.
The metadata file does not follow a custom `report` path: set `runMetadata` on the task to move it. It must differ
from the report, compiler catalog, scope files, not-judged file and aggregate outputs.
The summary and metadata use the same score. Each report ID must appear once and match the operator, file, line and
column in that task's catalog. A malformed row, an unknown verdict or a missing match makes the score unavailable.
The catalog reader checks the header, unique IDs and positive source coordinates before judging, including runs with
no tests. An ID ends in `#` followed by the decimal index the compiler emitted. For example, `:app#3` activates index 3,
and selectors `:app#+3` and `:app#03` leave it inactive.
The catalog stores the source path as plain text, with no escaping, so a mutated source file whose path contains a tab,
carriage return or line feed cannot be recorded. The compiler then reports one error naming those paths and writes no
catalog or scope file; rename the file or exclude its directory. Other paths, including spaces, backslashes and non-ASCII
characters, are written and read exactly as before, and the catalog header and format are unchanged.
The metadata stays in the build directory until `clean` removes it. Mutakt keeps it local.

### Assertion failure log

When a mutant execution or its verification control reports failed tests, `mutate` publishes `build/mutakt/failures.tsv` (under
`build/mutakt/<variant>/` for Android). The summary prints a link. To find it after `mutateAggregate`,
take a `current=true` row in `aggregate/tasks.tsv` and look up `failure_log` in the referenced run metadata.
Set `failureLog` on the mutation task to change the destination.

The UTF-8 TSV header is `record`, `mutant`, `attempt`, `test_id`, `exception`, `test_frame`. Look up the
mutant ID from `report.tsv`. Each `failure` row describes a failed test from an execution that returned a
valid result. Attempt 1 is the first execution of that mutant. A `control_failure` row identifies a failed test
that ran with mutations disabled while verifying the mutant in that row. Each mutant's control attempts are
numbered separately starting at 1, including passing controls and retries. A passing recovery preserves the
earlier failure. Passing attempts produce no rows. An initial baseline failure uses `baseline.log`.
The test ID uses the execution mode's verdict identifier
and the same escaping as the report. A repeat can name a different failed test when the mutant is `UNSTABLE`.
The frame gives the declaring test class and a positive line number when that class appears on the reported
exception's stack. Missing exception types and frames are `unknown`.

The `structured-v1` policy keeps the first reported exception type per test ID. It excludes assertion messages,
expected and actual values, full traces, file paths, and process output. As in the verdict report, a framework's
test ID can itself contain parameter values. Rows use at most 64 KiB per mutant or control attempt and the complete file
uses at most 1 MiB per mutation task. A final `truncated` row marks omitted rows. The existing verdict report
retains all its original identifiers regardless of diagnostic limits.

The task publishes this file with the report, before the completion marker. A fresh execution withdraws the last
log, including when no tests run. Before publication it checks the size and compares the staged bytes with the
runner's SHA-256 digest. An unexpected staging file stops publication. A skipped mutation task can leave its previous build files on disk,
and aggregation marks that task's reports as stale. Aggregation keeps a reference to each participating task's
metadata without copying the logs. Mutakt does not upload these files. If you explicitly enable remote Gradle
build caching for the mutation task, its declared outputs include the structured log.

The completion marker's `output_fingerprints` row binds the task, output roles, destinations and file contents
using SHA-256. After a Gradle build-cache restore, mutakt checks the restored generation even if the host's private
receipt describes a different run. The fingerprints contain no path text. Changing an output destination executes
the task so it can withdraw files at the old locations.

### Aggregate reports

Run `./gradlew mutateAggregate -Pmutakt=true` at the root to run registered mutation tasks in the same build,
including registered Android variant tasks, and merge their reports. Configuration cache is supported.
The summary names each project that applied mutakt to an unsupported module, including on configuration cache reuse.
These projects have no mutation task and contribute no mutants to the percentage.
The root build directory receives:

- `build/mutakt/aggregate/report.tsv`: the same report columns described above, with one row per unique mutant.
- `build/mutakt/aggregate/tasks.tsv`: metadata with a header and `task`, `current`, `report`, `catalog`, `reason`,
  `metadata` columns, identifying participating tasks, selected files, reasons for skipped or unjudged work and
  each task's [run metadata](#run-metadata) file.

Aggregation checks each report against its own catalog before merging suites. A duplicate ID within one task or
a conflicting source point aborts aggregation. Across suites, reports for the same ID and source point merge.
A `KILLED` result from one suite and `SURVIVED` from another merges
to `KILLED`. Any `UNSTABLE` or `CRASHED` result keeps that mutant unresolved, even if another suite killed it.
Diagnostics are combined without duplicates. The percentage is withheld if any selected catalog ID has no
report row, any mutation task was skipped, or any merged result is unresolved.

Reports from tasks that ran or were verified `UP-TO-DATE` in this invocation are current. Old reports from
skipped tasks are excluded. A source module with no own tests can still contribute to a valid unique score
when consumer reports judge all its selected catalog IDs through `targetProject`.

Per-task and custom report paths are honored. Keep module outputs separate; aggregate outputs must not
overwrite input reports or catalogs. Files stay local in build directories, and normal `clean` removes build
output. Aggregation does not upload data or capture full test stdout. It covers selected catalogs, without
claiming all source or supported mutation points are covered, and does not merge included builds.

- After acquiring its run lock, `mutate` withdraws its previous completion marker and results before checking the
  catalog and judgment options. It publishes the report and any skip reason first, then atomically publishes
  `run-metadata.tsv` last. File consumers should require this marker before reading a run as complete. Partial
  verdicts are available in `build/tmp/mutate/report.tsv`. A conflicting or unrecognized output destination
  stops the run so that an unrelated file is preserved.
- When nothing changed, `mutate` is `UP-TO-DATE` and `mutateSummary` prints the last summary again, or why the
  mutants were not judged. If `mutate` is skipped (`enabled = false`, `onlyIf`), `mutateSummary` prints nothing.
  `./gradlew mutate --rerun -Pmutakt=true` judges everything again.
- Editing a build file also makes `mutate` judge everything again: the settings file, each project's build file,
  every script (`*.gradle`, `*.gradle.kts`), `gradle.properties` and version catalog (`*.toml`) anywhere under a
  project directory (including `gradle/` and subfolders such as `config/`), buildSrc and included builds
  (`includeBuild`, build-logic: their scripts and everything under `src`), init scripts passed with `-I` and those
  Gradle reads by itself (`init.gradle`, `init.d` in the Gradle user home and installation), and `gradle.properties`
  in the Gradle user home and installation. Each build file counts
  with its path from the root directory, so swapping the contents of `gradle/a/policy.gradle` and
  `gradle/b/policy.gradle` counts as a change. Project build directories (also moved ones), folders named `build`,
  folders starting with `.`, `node_modules` and folders that cannot be read are not searched. A script applied from
  outside the project directories is not tracked; use `--rerun` after changing one. When `mutate` runs the Gradle `test` task,
  it also tracks local files on a resolved `buildscript` classpath, including those of an applied script.
- Changing a JVM argument file configured on `test` (`jvmArgs("@jvm.args")`, read from the test working directory) also makes
  `mutate` judge everything again. So does replacing a `-javaagent` jar or `-agentpath` library at the same path, also
  one named in such a file (relative paths are read from the test working directory). The agents of JaCoCo and Kover
  follow the plugin version in the build script and are not hashed.
  Quote paths containing `#` in a JVM argument file. For example, `"-Djava.io.tmpdir=scratch#cache"` passes the
  full path to Java. An unquoted `#` starts a launcher comment and can discard part or all of that argument.
  When running the Gradle `test` task, `mutate` also tracks `@` files added by its `doFirst` actions. Declare the file
  with `inputs.file("runtime.args")` on `test` so that ordinary `test` also reruns when the options change.
  If a hook reads another file to decide which options to use, declare that file as a test input too.
- A changed environment variable that the tests see, also one from your shell, makes `mutate` judge everything again.
  Variables that shells and terminals set per folder, session or command do not count: `PWD`, `OLDPWD`, `SHLVL`, `_`,
  `WT_SESSION`, `TERM_SESSION_ID`, `ITERM_SESSION_ID`, `TMUX_PANE` and names starting with `=` (cmd.exe's `=C:`,
  `=ExitCode`). Variables that change with every agent or IDE session do not count either, because they would make a
  run of hours start over whenever the session changes: `CLAUDE_*`, `CLAUDECODE`, `AI_AGENT` (holds the agent name
  and version, so it changes on agent updates), `CODEX_*`, `PASEO_*`, `VSCODE_*`, `SESSIONNAME` and `EFC_*` (Windows 11
  names it `EFC_<explorer PID>_<hash>`, which changes on every logon). Other variables count, so switching between an
  IDE and a terminal can judge everything again. Variables the build sets or removes on `test` are always tracked,
  even if a name above matches. When `mutate` runs the `test` task in a separate build, that build gets your shell
  environment as it is, so the shell value of a variable that `test` overrides also counts (a `doFirst` can read it).
  To ignore more, list names (`*` matches any characters) in `ignoredEnvironmentVariables`; the test JVM still
  receives them:
  `mutakt { ignoredEnvironmentVariables.add("MY_SESSION_*") }`
  Ignore only variables your tests do not read: if a test reads one, `mutate` reuses a stale verdict after it changes.
- To reproduce a reported failure, run `test` with that mutant on:
  `MUTAKT_MUTANT=':app#3' ./gradlew :app:test --rerun -Pmutakt=true`

## How `mutate` runs your tests

Every test run, including baseline, mutant and verification runs, starts fresh JVMs, so state in memory never leaks
from one run into the next, but files and databases on disk do. By default, mutakt uses the JUnit Platform
Launcher directly for simple suites. With `useJUnit()` (including Gradle's JUnit 4 default) it selects only
Vintage and the classes Gradle's JUnit 4 detector runs. A concrete child can run a method annotated with
`@org.junit.Test` on its abstract parent. Reading the class files also lets mutakt skip helpers with a
`testCompileOnly` type as Gradle does. With `useTestNG()` it passes Gradle's selected classes to the TestNG engine.
Gradle skips a child whose only TestNG annotation is a method-level `@Test` on an abstract parent. A
class-level TestNG `@Test` on that parent makes Gradle select the child. The engine skips
classes without `@Test` that Gradle still hands to TestNG, such as a class with only `@BeforeSuite`; when the compiled
test classes have one, `"auto"` runs the `test` task in a separate build instead and names the class. `useJUnitPlatform()` keeps the task's engine
and tag filters. When `test` has include/exclude method filters, JUnit 4 categories, TestNG groups, suite XML,
listeners or ordering options, listeners registered on the Gradle test task (including `beforeTest` and `afterSuite`), `forkEvery`,
`maxParallelForks > 1`, extra task actions such as `doFirst`/`doLast` (Kover's own `doFirst` does not count),
`finalizedBy` (except JaCoCo and Kover reports and verification), tests selected on the command line
(`./gradlew test --tests Weak mutate -Pmutakt=true`) or
`onlyIf`, it runs the actual Gradle `test` task in a separate build for each run and logs which setting made it
choose that. This preserves class splitting, per-worker heaps, hooks, task dependencies and finalizers, at the cost
of Gradle startup time. A test task with `dryRun` enabled, including `./gradlew test --test-dry-run mutate -Pmutakt=true`,
produces an empty mutation report and records the dry-run reason in every execution mode. Its test bodies run
zero times. If an `onlyIf` of `test` is false, the mutants are not judged and the reason says so.
With `auto` or `gradle`, a user-supplied `onlyIf` (or an unreadable condition list) makes each invocation run the
real test task again, including after a previous successful run. With forced `junit`, mutakt warns and runs directly.
Changes to registered scalar test inputs also invalidate the previous verdict. Mutakt fingerprints supported values
with SHA-256 and reruns when a value cannot be tracked. A suite with stable inputs and no custom condition can stay up to date.
For Gradle test execution, `mutate` saves the paths and SHA-256 hashes observed by the nested builds in its local receipt.
It reruns if a file changed, a fork left an incomplete record, or the forks observed different contents for the same path.
Gradle can reuse the local up-to-date result and configuration cache. Build-cache storage and retrieval of this task's
result are disabled in this mode because the complete list of inputs is first known during execution.

Set `mutakt { testExecution.set("gradle") }` to always use the actual task, including Gradle method filters,
JUnit 4 categories, TestNG groups and `onlyIf`. `"junit"` uses the direct Launcher and reports native framework
settings it cannot reproduce or an incompatible adapter. `"auto"` is the default and uses Gradle for those cases.
The nested build reuses prepared classes, the original Gradle installation and project properties. Its task
history and test reports are isolated; JaCoCo and Kover report and verification finalizers (`koverVerify`,
`koverHtmlReport`, ...) are skipped and Kover's `doFirst` that deletes the binary coverage report is removed, to
preserve ordinary coverage. Mutation runs write their Kover coverage elsewhere, so a Kover verification there would
read no coverage and fail. Command-line `--tests` patterns of the outer `test` apply to the nested `test` as well.
Each nested build uses the calling Gradle invocation's worker limit, including `--max-workers`. It also honors
`--offline` and user task exclusions (`-x`) in the calling project's scope. For example,
`build mutate -x test` skips the ordinary test invocation and still uses the backing test task for mutation
testing. Other tasks matched by the same exclusion stay excluded. The outer build's `--dependency-verification`,
command-line `--include-build` and `--refresh-dependencies` options do not carry over to the nested build.

Both execution modes use these settings of your `test` task:

| Setting | Example |
|---|---|
| JDK | `kotlin { jvmToolchain(17) }` |
| JVM arguments, heap size, assertions | `jvmArgs(...)`, also `jvmArgs("@jvm.args")`; `maxHeapSize` (512 MB per worker if unset, as under `test`); `enableAssertions` |
| System properties | `systemProperty("mode", "x")` |
| Environment variables | `environment("MODE", "x")`, applied to the current build's environment, also when the configuration cache is reused. A `null` value (Groovy `environment 'X', System.getenv('UNSET')`) reaches the tests as the text `null`, as under `test` |
| Working directory | `workingDir = file("work")` |
| Tags and engines | `useJUnitPlatform { excludeTags("slow") }` |
| Test class patterns and order | `exclude("**/*IT*")`; classes run in the order `test` uses |
| Classpath and test classes | `classpath += files("extra")`, `testClassesDirs = ...` |
| Tasks it depends on | `dependsOn(prepareTestData)` |
| Timeout | `timeout = Duration.ofMinutes(10)` ([time limits](#time-limits)) |
| Enabled | `enabled = false` makes `mutate` skip the module with a warning |

Limitations of direct JUnit execution (use `testExecution.set("gradle")` when these settings are needed):

| Setting | Effect, and what to do |
|---|---|
| `filter { includeTestsMatching(...) }`, `test --tests ...` | The tests it leaves out run too. mutakt warns and multiplies the first run's configured time limit by 10 |
| `forkEvery`, `maxParallelForks` | All test classes of a run share one JVM and its heap ([more heap](#troubleshooting)). mutakt warns about both |
| `doFirst`, `doLast` | Never run for `mutate`, so settings made inside `doFirst { }` do not reach the tests. Forced `"junit"` warns about them. Set them at configuration time |
| `finalizedBy` | `"auto"` selects Gradle execution (except for JaCoCo and Kover reports and verification); forced `"junit"` warns that it is not applied |
| `onlyIf { }` | `"auto"` selects Gradle execution; forced `"junit"` warns that it is not applied and runs the tests anyway |
| Gradle test, output and metadata listeners registered on the task | `"auto"` uses Gradle to run the callbacks. Forced `"junit"` warns that it skips them |
| JUnit 4 categories, TestNG groups, suite XML, listeners and ordering | `"auto"` applies the native settings with Gradle. Forced `"junit"` reports which setting requires Gradle |
| A TestNG class with only suite, test, group hooks or `@Factory` (no `@Test`) | `"auto"` selects Gradle execution; forced `"junit"` does not run that class, so its hooks do not run |

With either mode, JaCoCo runtime APIs remain available with `output=none`, also when Kover uses JaCoCo. Kover's own
agent still instruments the tests and writes to `build/tmp/mutate/kover` instead. Mutation runs do not write or
delete ordinary coverage files (JaCoCo's `build/jacoco`, Kover's `build/kover/bin-reports`) or open coverage sockets.
Other `-javaagent`s still apply. If you explicitly force `"junit"` while
`test` splits classes, its one JVM uses the JVM's default heap unless you configure a heap size.

If the run without mutants fails, `mutate` stops, shows the end of `build/tmp/mutate/baseline.log` and points at
settings that direct execution cannot apply when that mode is in use. Lines over 8 KiB are cut there
(`... (line cut)`), not in the log.

The console uses UTF-8 first and the test JVM's default charset for undecodable bytes. Ambiguous byte sequences
cannot identify their encoding by themselves. Set `mutakt { logCharset.set("MS949") }` (or another ASCII-compatible
charset such as `UTF-8`) to choose explicitly. `auto` restores mixed decoding; the original log bytes are always kept.

Changes to the parent environment invalidate the configuration cache so explicit values and removals on `test`
remain correct, including a value initially equal to the shell and a variable added later. The separate verdict
fingerprint still avoids rerunning mutants when only shell bookkeeping changes.

mutakt adds to every test JVM (its `-D` values come after yours and win):

- the mutant, as `-Dmutakt.mutant=<id>` and as the environment variable `MUTAKT_MUTANT`, empty without a mutant
- `-Dmutakt.worker`, 1 unless runs are [parallel](#parallel-runs-opt-in). Direct execution also sets
  `org.gradle.test.worker` to that number; actual Gradle execution assigns its own worker number to each test JVM
- a fresh UUID in `-Dmutakt.runId` and `MUTAKT_RUN_ID` for every attempt, including controls and retries.
  Child processes inherit the environment variable. Gradle test forks within one attempt share the UUID;
  combine it with `org.gradle.test.worker` when each fork needs its own resource
- a new, empty `java.io.tmpdir`, deleted after the run. Mutakt creates a folder with a 4-character name under the
  directory your `test` task chooses, including through a JVM argument file or a `doFirst` action on the Gradle task.
  The default parent is the system temp directory. Paths are 5 characters longer than under `test` (mind Unix socket paths,
  at most about 100). The property ends in a directory separator. If that parent has characters outside the Windows
  code page, the folder goes in `build/tmp/mutate`
- UTF-8 standard output and error. Standard input is closed, as under `test`
- `-XX:-DontCompileHugeMethods` by default, so mutated methods over 8000 bytes still get JIT-compiled.
  `-Pmutakt=true` adds it to the `Test` tasks of every module that applies mutakt, so `test` gets it too.
  Replacing `jvmArgs` keeps the default; an explicit `-XX:+DontCompileHugeMethods` overrides it

Before the run without mutants, the runner copies the test classpath to `build/tmp/mutate/cp` and every test JVM,
with or without a mutant, loads classes and resources from that copy. Copied are all directories (classes,
resources, the mutant compilation) and every jar except verified artifacts of Gradle's dependency store
(`<Gradle user home>/caches/modules-2/files-2.1/<group>/<module>/<version>/<SHA-1>/<file>` whose content has that
SHA-1; their names are their content, so mutakt treats them as unchanging). Other files under Gradle's caches, jars of
included builds, `mavenLocal` and other modules are copied. So another build that deletes classes and writes them back,
or rewrites a jar, during the run no longer changes the verdicts. A cancelled or killed `mutate` leaves the copy; the next
`mutate` (or `clean`) deletes it, and a copy it cannot delete yet, such as one a virus scanner still holds, does not stop
that run.

What this guarantees: the run without mutants and all mutant runs read the same bytes, the ones read while copying.
After copying, mutakt reads every source again; if anything changed, it copies once more, and if it changed again,
`mutate` stops. It cannot prove that independently written files came from one build, so start `mutate` when no other
build is writing them. Test classes that are missing from the copy stop the run. In `testExecution` `gradle` mode the
nested `Test` task gets the copy for its classpath, `testClassesDirs` and `-javaagent` arguments; if a `doFirst` action
or plugin puts another classpath or `testClassesDirs` back, `mutate` stops instead of judging on live classes.

- The copy is limited to 1 GiB and 200,000 files: `mutakt { snapshotMaxBytes.set(…); snapshotMaxFiles.set(…) }`.
  Above a limit `mutate` fails and says which limit to raise; it never falls back to the live classpath.
- Resource and class URLs point under `build/tmp/mutate/cp`. The classpath keeps its order, so the class loader
  finds the same classes and resources in the same order as under `test`, and files relative to the test's working
  directory are read in place. Code that turns a resource URL into a file and walks to `build/…` from there sees the
  copy.
- A copied jar whose manifest has a `Class-Path` attribute stops the run. Such references are resolved next to the
  jar, can load files outside the copy, and are searched right after their jar, so a copied jar could load other
  classes or resources, or the same ones in another order. mutakt does not support such jars yet. Jars from Gradle's
  dependency store are read in place, so their `Class-Path` (as in `jaxb-runtime` 2.3) resolves as under `test`.
- A link (symbolic link, Windows junction) inside a classpath directory stops the run; a classpath entry that is itself
  a link is copied from its target.
- `-javaagent` jars follow the same rules: a copied agent's argument points to the copy and keeps its options after
  `=`; agents from Gradle's dependency store are read in place. An agent whose manifest has `Class-Path` or
  `Boot-Class-Path` (resolved next to the jar, as in some vendor APM agents) or cannot be read, and an agent that is
  missing or not a file while copying, is not copied: its argument stays as it is and the run goes on.
- AGP's `com/android/tools/test_config.properties` (read by Robolectric) in a copied directory or jar: the files and
  directories its `android_merged_manifest`, `android_merged_resources`, `android_merged_assets` and
  `android_resource_apk` name by absolute path inside the build's root directory are copied too, and only the copy of
  the properties file is changed to point at them. Other keys, relative paths, URLs, and paths that are missing or
  outside the root directory stay as they are.
- Not copied, and so still read live: files a test opens by path, other absolute paths in classpath configuration,
  `-javaagent` jars whose manifest has `Class-Path` or `Boot-Class-Path`, `-javaagent`s that an `@` argument file,
  `JAVA_TOOL_OPTIONS` or a `doFirst` action adds, and anything else outside the classpath. The copy also does not keep
  tests from colliding on ports, databases or other shared resources.

If a test changes classes in the copy during the run, `mutate` stops with
`mutakt: classes the tests load changed during the run`.

### Time limits

| Run | Limit |
|---|---|
| Without mutants, first | Direct execution: your `test` task's `timeout` × its `maxParallelForks`, multiplied by 10 if it has a `filter`. Gradle execution: your `test` task's own `timeout`, as under `test`; later runs ignore it and use the limits below. Unset means no configured limit |
| Mutant | L = 3 × the first run's time × effective mutation concurrency + 5 s. Running over it only starts timeout verification |
| Without mutants, during timeout or failure verification, or after a run that ended without results | 2 × L; if it times out or leaves an invalid result, once more at 3 × that limit |
| Mutant, repeated during timeout or failure verification | The larger of 2 × L and 6 × the time the run without mutants just before it took, + 5 s |

For Gradle execution, the measured run time includes Gradle startup. The `test` task's `timeout` applies only to the
first run without mutants; mutakt removes it from every later run, which its own limits bound. A run that Gradle itself
stops, by that timeout or by a lock wait, is never a verdict: a mutant run goes to timeout verification and is never
confirmed as `TIMED_OUT` by it; a run without mutants is retried like one that timed out. This covers what the build
init script of mutakt sees. A lock wait that ends Gradle before that script runs (very early Gradle startup) leaves no
record and is still reported as `CRASHED`. More generally, a mutant run whose separate build fails before the `test`
task starts its tests (a task it depends on fails, Gradle runs out of memory, a lock wait) is `CRASHED`: the other
mutants are still judged, the report is published with the score withheld, and a warning names that run's output
under `build/tmp/mutate/crashes`. The same failure in the first run without mutants stops `mutate`, and a
`test` task that ran on another classpath than mutakt's copy still stops it. If a build has already finalized the
`timeout` property of the `test` task, mutakt cannot remove it and warns once with the reason Gradle gave; the run is
then stopped by Gradle at that timeout, which is still not a verdict. A timeout in a preparation
task or a hook is subject to that task's own Gradle timeout.

A run over its limit is killed, so its `@AfterEach` methods, `finally` blocks and shutdown hooks do not run. The
extra run without mutants checks that nothing it left behind breaks the tests. If they fail twice in a row, `mutate`
stops with `mutakt: tests no longer pass without any mutant after the test JVM of mutant :#3 was killed ...`. If
they fail only once, `mutate` warns that a test may be flaky and goes on. Let fixtures tolerate leftovers (delete
before create, `DROP TABLE IF EXISTS`), or keep their files under `@TempDir` or `java.io.tmpdir`.

A timeout is judged by comparison with runs without mutants made at the same time, with all other mutation runs paused: a run without mutants, the mutant again, then another run without mutants. A round confirms the timeout when the repeat hits its limit and that limit is at least 4 × what the run without mutants after it took. `TIMED_OUT` needs two such rounds in a row, each ended by a new run without mutants. The round that would make it `TIMED_OUT` runs the mutant twice in a row, with no run without mutants between, and both must hit the limit: a suite whose state alternates between runs (a run that finishes leaves a file that makes the next run hang, and the hanging run removes it) would otherwise slow every repeat and none of the runs without mutants. If the second repeat finishes, the mutant is `UNSTABLE`. A busy machine slows the runs without mutants as well, so it makes verification longer but does not turn a mutant that finishes into `TIMED_OUT`. If a round does not confirm, the verification goes on once more with the run without mutants after it as the new reference; if the next round does not confirm either, the mutant is `UNSTABLE` with `the timeout was not confirmed`. A repeat that finishes is judged by its result; with parallel runs it makes the mutant `UNSTABLE`, unless the first run was stopped by Gradle, which is then judged by the repeat as in a serial run. A run without mutants that fails, even if it passes when run again, makes the mutant `UNSTABLE` and leaves the score unavailable. Under Gradle execution, a run that reaches its limit before the `test` task started its tests never counts. A run that wrote its results before the limit but was slow to exit is judged by those results. A run still moving its result file into place at the limit gets up to 2 s more to finish; a result that is still unfinished then, or malformed, is invalid, which makes a mutant run `UNSTABLE` and a run without mutants run once more like one that timed out. A run without mutants that is invalid again when run once more stops `mutate`, in failure verification as in timeout verification. A Gradle lock wait or task timeout never counts. A mutant that never ends costs L, three runs without mutants and at least three repeats of 2 × L or more; on a busy machine the repeats grow with the runs without mutants.

A run without mutants that exceeds its limit absorbs short CPU stalls, for example from an antivirus: it is run once more at 3 × that limit. If it passes, `mutate` warns and judging goes on. If it times out again, `mutate`
stops with `... nor within ... when run once more ... The machine may be too busy, or state it left behind, such as a
lock file, makes a test hang.` Run it again when the machine is quiet. Controls that cannot recover stop mutation testing.

The first run puts all test classes in one JVM, one after another, while `test` can spread them over
`maxParallelForks` JVMs at once, hence the factor. If it still runs over, `mutate` stops with `mutakt: tests did not
finish within 20m even without any mutant; a test may hang. The limit is the timeout of the test task (10m) times its
maxParallelForks (2)`.

While one run takes longer than a minute, `mutate` prints a line every minute, such as `mutakt: mutant :#3 is still
running after 2m (time limit 3m 17s)`, so CI jobs that stop silent builds keep going. Runs without mutants show as
`the test run without mutants`, with `no time limit` if they have none.

### Child processes

Processes your tests start get the mutant through `MUTAKT_MUTANT`, so a test that runs your code in a child JVM
can kill its mutants. Code runs without the mutant where the variable cannot reach: a child started with a
cleared environment, a container, another machine. Mutants that only such tests could kill show as `SURVIVED`.

- A child that gets a cleared or replaced environment must be given the mutant again. Pass the variable on:

  ```kotlin
  val builder = ProcessBuilder(command)
  builder.environment().clear()
  builder.environment()["MUTAKT_MUTANT"] = System.getenv("MUTAKT_MUTANT").orEmpty()
  ```

  If it cannot take an environment, pass the property and the classpath of the test JVM. That classpath is the copy
  that holds the mutated classes:

  ```kotlin
  ProcessBuilder(java, "-Dmutakt.mutant=${System.getProperty("mutakt.mutant")}",
      "-cp", System.getProperty("java.class.path"), "MainKt")
  ```

  `IsolationTest` checks both: a child without the variable runs without the mutant, and with the property it is
  killed.
- Code in a container or on another machine cannot be killed by a mutant, because it does not run the mutated
  classes: passing the number is not enough. Tag such tests and leave them out of mutated builds, as with
  [architecture rules](#architecture-rules-archunit).
- To run one child without the mutant, give it `-Dmutakt.mutant=`. The property beats the variable.
- With `MUTAKT_MUTANT` exported in your shell, every `test -Pmutakt=true` runs with that mutant on. `mutate` is
  not affected.

What happens to processes a test leaves running depends on the OS. Test JVMs and their descendants are contained
before user JVM agents start, and terminated after `Runtime.halt`, JVM crashes, timeouts or runner cancellation:

- Windows: a Job Object, with no breakaway allowed.
- Linux: a process group, plus a subreaper that adopts orphans. Descendants that left the group with `setsid` or a
  double fork are found and terminated too.
- macOS: a process group only. A process that leaves it with `setsid`, or that launchd adopted, can remain
  (not verified; CI has no macOS).
- All systems: a process started through another service (Docker, `systemd-run`, ssh, the Windows task scheduler or
  WMI) is not a descendant and is not stopped. Stop it in the test.

## Parallel runs (opt-in)

By default mutakt runs one mutation run at a time. You can let it run several at once:

```kotlin
mutakt {
    maxParallelForks = 4
    maxConcurrentTestProcesses = 8 // optional cap on configured test JVM slots
}
```

Each mutation run runs your **whole test suite** against a different mutant, so the same test runs
in several JVMs at the same time. This is not the same as Gradle's `test { maxParallelForks }`,
which splits test classes across JVMs so that a test never runs alongside itself. Tests that are
safe there can still collide here.

`maxConcurrentTestProcesses` limits configured test JVM slots. Direct execution uses one slot per mutation
run; Gradle execution uses the original `test.maxParallelForks` slots per run. Effective mutation concurrency
is the smaller of `maxParallelForks` and the budget divided by slots per run, rounded down. A budget too small
for one run is rejected. Without this optional budget, `maxParallelForks` controls mutation concurrency.

This cap excludes Gradle processes, helper processes, native memory and other external processes. Task hooks
that change the number of forks at runtime can exceed it. It does not impose a memory limit: each test JVM
keeps the configured test heap settings, so choose concurrency and heaps together for the available memory.

### Risks

Each of these can make verdicts wrong. Turn parallel runs on only if your tests are free of them.

| Risk | What happens | Wrong verdict |
|---|---|---|
| Tests use a fixed file, directory or database (a file under the project directory, a SQLite file, a shared dev database) | Runs overwrite or lock each other | **UNSTABLE** if isolated verification disagrees; reproducible contamination can still cause **KILLED**. Rarely **SURVIVED** because a run read another run's data |
| Tests open a fixed network port | Only one JVM can bind it | **UNSTABLE** if the failure disappears in isolation; a reproducible failure can still produce **KILLED** |
| CPU contention | Runs get slower than the run without mutants, which runs alone. mutakt scales the time limit with effective mutation concurrency and verifies parallel timeouts in isolation, but a busy machine can still exceed it | **TIMED_OUT** only if the repeat times out in two rounds in a row, each at least 4 × as long as the run without mutants after it; **UNSTABLE** if the runs without mutants slow down during timeout verification. A load burst that starts right after one run without mutants, ends before the next and slows the machine at least 4–6 × in between can still look like a timeout |
| Memory | Each concurrent mutation run has the heap described [above](#how-mutate-runs-your-tests). Gradle execution also starts a build process and up to `test.maxParallelForks` test JVMs per run. A JVM that runs out of memory ends without results | **CRASHED**, leaving the score unavailable |
| Timing-sensitive tests | They fail more often under load | **UNSTABLE** if isolated verification disagrees; repeated coincidental failures can still produce **KILLED** |

### What mutakt does about it

- The run without mutants always runs alone, and so does the extra run after a run that did not finish.
- A timeout is repeated alone between runs without mutants, with other mutation runs paused. It becomes `TIMED_OUT`
  only when the repeat outlasts the run without mutants after it at least four times, in two rounds in a row. See
  [Time limits](#time-limits).
- The time limit is multiplied by effective mutation concurrency, so a mutant that never finishes is detected that much later.
  A slow mutant can finish within the longer limit and be `KILLED` or `SURVIVED` instead of `TIMED_OUT`.
- Every test run gets a new, empty `java.io.tmpdir`, deleted when the run ends. Links inside it
  (symbolic links, Windows junctions) are removed without following them, so their targets are never touched.
  On Windows, read-only files are removed without clearing the read-only attribute, so a hard link to a file outside
  (a local `git clone`) neither keeps the folder nor makes that file writable.
- If `mutate` is cancelled or killed, a later `mutate` on the same machine deletes the `java.io.tmpdir` folders it left,
  even after `clean`. They are recorded in a private per-user `mutakt-runs-*` folder beside them. A folder is deleted
  only when the runner that recorded it has ended, no running runner has recorded the same name, the record and the
  folder belong to the same user, the folder is not a link, and it still has both the recorded identity (on Windows the
  NTFS or ReFS volume serial number and 128-bit file ID plus creation time; elsewhere the device and inode number) and
  the random token mutakt attached to it. The token is a user-defined attribute (an extended attribute on Linux and
  macOS, an alternate data stream on Windows), so the folder still lists as empty. A folder re-created under the same
  name has no token and is kept, even if the file system reused its inode or file ID.
  A folder is not recorded, and so is left behind if the run is killed, when the record folder exists but is not a
  private directory of the user, when the file system does not support user-defined attributes (for example `tmpfs`
  before Linux 6.6) or, on Windows, a stable file ID (FAT, exFAT, some network shares), or when the runner is killed
  between creating the folder and recording it. When the file system rules out records, the runner prints a warning.
  Run folders from mutakt versions before this change (`build/tmp/mutate/run-*/tmpdir.txt`) are kept and reported, not
  followed: delete the folder named in each `tmpdir.txt`, then the `run-*` folder.
- Each concurrent mutation run gets a `mutakt.worker` number from 1 to the effective mutation concurrency.
  Direct execution also sets `org.gradle.test.worker`; Gradle assigns its own test worker numbers.
  Worker numbers are reused. Use `mutakt.runId` or `MUTAKT_RUN_ID` for a fresh resource namespace on every
  attempt, adding `org.gradle.test.worker` for separate Gradle forks. Tests must use that namespace themselves:
  mutakt does not create isolated external databases or change fixed ports and paths automatically.
- The `mutate` tasks of different modules, and of builds joined with `includeBuild` in one invocation, run one
  after another, also with `--parallel` or the configuration cache. A `test` task in the same invocation, or another Gradle invocation, can still overlap: run `mutate` alone.
- A warning is printed whenever more than one test JVM may run at once.

### How to decide

1. Run `./gradlew mutate --rerun -Pmutakt=true` twice with `maxParallelForks = 1`, copying
   `build/mutakt/report.tsv` after each run. If the two differ, the suite is [flaky](#flaky-tests) and step 2
   tells you nothing.
2. Run with the value you want and compare. Ignore rows that are `TIMED_OUT` with 1, because the parallel run has
   a longer time limit. Any other difference means some tests collide: keep `1`, or make those tests pick their
   ports and paths from `mutakt.worker`.

The comparison cannot show state that leaks the same way in both modes.

## Compatibility

| | Supported |
|---|---|
| Modules | Kotlin/JVM (`kotlin("jvm")`), `main` sources; Android application/library local unit-test variants ([details](ANDROID.md)). No Kotlin Multiplatform or device mutation execution |
| Java | 17 or newer for Gradle, 11 or newer for tests (JUnit 6 itself needs 17, so use JUnit 5 there); your code may target Java 8 or newer |
| Kotlin | 2.4.21 only — compiler plugins are tied to one Kotlin version; `-Pmutakt=true` builds on other versions stop with a message |
| JUnit | 5 and 6 through your project's JUnit Platform version; Kotest through its engine. JUnit 4 and TestNG through native Gradle execution or their Platform engines |
| Gradle | Kotlin/JVM: 8.3 or newer, tested with 8.3 and 9.8.2. Android uses the [separate AGP matrix](ANDROID.md). On older versions mutakt does nothing but warn; `-Pmutakt=true` builds, `mutate` and build scripts with a `mutakt { }` block stop |

For direct execution of JUnit 4 or TestNG, keep `useJUnit()` or `useTestNG()` and add the matching engine.
Vintage 5/6 needs JUnit 4.12 or newer. The supported TestNG adapter, 1.0.6, needs TestNG 6.14.3 or newer.
When mutakt cannot verify the adapter on the test runtime classpath, `"auto"` runs the original Gradle test
task. Forced `"junit"` reports the required adapter. Use Vintage 5.14.4 for test JVMs older than Java 17.

```kotlin
testRuntimeOnly("org.junit.vintage:junit-vintage-engine:6.1.3")  // JUnit 4, or kotlin("test") without useJUnitPlatform()
testRuntimeOnly("org.junit.support:testng-engine:1.0.6")        // TestNG
```

## Mutation operators

| Operator | Mutation |
|---|---|
| `NegateComparison` | `a < b` ↔ `a >= b`, `a <= b` ↔ `a > b` |
| `ConditionalBoundary` | `a < b` ↔ `a <= b`, `a > b` ↔ `a >= b` |
| `NegateEquality` | `a == b` ↔ `a != b` (including `Float`·`Double`). Skips comparisons guarding a smart cast as described below. |
| `RemoveBooleanNegation` | Explicit built-in Boolean `!a` or `a.not()` → `a`. Excludes custom operators, generated negations (`!=`, `!in`, `!is`, null guards), and negations guarding a smart cast. Equivalent mutants can occur. |
| `RemoveUnitCall` | Remove ordinary calls returning exactly `Unit` (including Java `void` and ordinary functions named `invoke`), while evaluating the receiver and supplied arguments once in order. A null Java receiver still fails at the call, after the arguments, and the removed call does not fail. A `@JvmStatic` function of an `object` initializes the object only when called, so its removed call leaves the object uninitialized. Excludes nullable/value returns, inline, suspend, generic, accessor, function-value, `operator fun invoke`, omitted-default, inherited fake override, nonordinary-origin and `kotlin.*` runtime/helper calls. |
| `ReplaceArithmetic` | `+` ↔ `-`, `*` ↔ `/`, `%` → `*` for signed primitive numbers (`Byte`, `Short`, `Int`, `Long`, `Float`, `Double`), including mixed numeric overloads with identical operand and result types. Skips `x + 0`, `x - 0`, `x * 1`, `x / 1`, `x * -1` and `x / -1` with a constant of exactly that value on the right, whose replacement always gives the same value. The right operand counts as a constant when Kotlin evaluates it as one in the original source (`-1L`, `3 - 2`), not a call of a user function such as one named `unaryMinus`. When either operand is `Float` or `Double`, `* ±1` and `/ ±1` are skipped (both give exactly `x` or `-x`, also for `-0.0`, infinities and `NaN`). `± 0` and `± 0.0` are also skipped when the left operand is an integer type (`b + 0.0` for a `Byte b`), since a converted integer is never `-0.0`; they stay when the left operand is `Float` or `Double`, since `-0.0 + 0.0` is `0.0`. Fractional constants such as `price * 1.1`, `n + 0.5` and `n * -1.5f` are always mutated |
| `ReplaceLogical` | `a && b` ↔ `a \|\| b`, keeping short-circuit evaluation. Excludes the `,` and guard joins of `when (x)` branches and expressions inside calls rewritten by power-assert. |
| `TrueReturn`, `FalseReturn` | Return `true` / `false` from a function declared to return `Boolean` |
| `ZeroReturn` | Return `0` from a function declared to return non-null `Byte`, `Short`, `Int`, `Long`, `Float` or `Double` |
| `NullReturn` | Return `null` from a function whose declared return type is marked nullable (`String?`, `Int?`, `T?`) |

Arithmetic mutations preserve left-to-right, once-only operand evaluation. User-defined operators, unsigned numbers,
`Char` arithmetic, string concatenation and unary operators are not mutated. Integer `*` → `/` can introduce division
by zero, as expected for this mutation.

For expressions Kotlin folds at compile time, each mutation changes one source operation before Kotlin folds the
whole alternative. This preserves string content and reference identity (`===`) in both the original and the edited
expression. Each reachable source operation counts once toward the enclosing method's mutation limit, even when
two operators apply to it. The compiler records a `size_limit` entry when the number of IR nodes times the number of
emitted alternatives exceeds 65,536.

Logical mutations evaluate `a` once and first, then evaluate `b` only when the active operator needs it.
Switching `x is String && x.length > 0` to `||` can evaluate the right operand with a non-string value and throw
a cast exception. In `when (val y = x)`, a source-written operator such as the `&&` in
`else if y == 1 && ready ->` gets its own mutant. Kotlin's implicit joins in `1, 2 ->` and `1 if ready ->`
keep their original evaluation order.

For `false && x > 2`, only swapping the outer operator can evaluate the comparison. Mutakt records the two
right-hand comparison mutants as `eliminated` and excludes them from the score and the method's mutation budget.
The outer mutant still runs the original right operand, including its side effects and exceptions. The same rule
applies to `true || rhs`, branches skipped by a known Boolean condition, and unselected bodies of a constant
`Int` subject with distinct constant keys. Built-in comparisons of immutable primitive values can also rule out
a branch. In both `if (x > 0 && x <= 0)` and `if (x < y && x >= y)`, the second comparison is false whenever
the first is true. Changing the inclusive second comparison to a strict one cannot affect its result on that path,
so its `ConditionalBoundary` mutant is eliminated. Negating either comparison or swapping the logical operator can
still change the result. If a guard returns when `x < y`,
the analysis also rules out a later `if (y > x)` body on the continuing path. A call returning `Nothing` can end
that path inside a condition, assignment, string template or vararg. A deferred lambda's body runs when invoked.
The analysis follows normal completion through `try`/`finally` and loop exits. It also tracks which combinations of
immutable Booleans can reach a branch. For example, inside `if (a || b)`, a body guarded by `!a && !b` is unreachable.
A handler for an `Exception` inherits only facts that hold at every possible throw in its `try`. A call, cast or
unboxing that can also throw keeps the corresponding handler path reachable. For a local integer initialized to zero,
a positive value implies that at least one write ran. The compiler uses a guard on those writes only when it accounts
for all of them and the guard uses values fixed for that local's lifetime. Getters and other mutable reads can change
between evaluations. Floating-point comparisons include `NaN` among their possible inputs.

Return-value mutations evaluate the returned expression once, with its side effects and exceptions. In a suspend
function the replacement happens after successful completion, including a delayed resume. With the return mutant
inactive, a tail call forwards the original continuation and boxed result, including a null passed through erased
generics. Where the original Kotlin code unboxes a Java value, a null still fails at that conversion.
Return mutants apply to functions declared with `fun` (top-level, member, local and anonymous
functions, inline and suspend functions, custom getters), including expression bodies and a `return` inside an inline
lambda that leaves the enclosing function. The result of a lambda, a `return@label` that leaves the lambda,
constructors, `tailrec` functions (wrapping the value would take the recursive call out of tail position), default
accessors, compiler-generated members and returns of type `Unit` or `Nothing` are not mutated. Types not listed above (other
references, `Char`, unsigned numbers, value classes, a type parameter `T` without `?`) keep their return values. A
return of the same constant (`= true` for `TrueReturn`, `0` for `ZeroReturn`, `null` for `NullReturn`) gets no
mutant, since no test could detect it; this includes a constant expression the compiler folds to that value (`1 - 1`,
`1 < 2`). The same holds when every normal completion of the returned expression gives that constant: each branch of
an `if` or a `when` with `else`, the body and every `catch` of a `try`, and the last expression of a block. Branches
of type `Nothing` (`throw`, `error()`, `TODO()`, a call returning `Nothing`) never complete and are ignored, so
`if (x > 0) true else error("neg")` gets no `TrueReturn`, while `if (c) true else false` keeps both. Returning `x - x` for the same immutable signed integer also omits `ZeroReturn`. The subtraction can
still be changed to addition. Repeated getter calls, narrowing conversions and floating-point subtraction are
evaluated separately. `-0.0` is still mutated to `0.0`. A mutant can still be equivalent when the
value happens to equal the constant on every tested path, for example a `hashCode()` that is never compared or a
nullable result that is always `null` in practice. In the catalog, a return mutant points at the `return` keyword, or
at the start of the expression for an expression body, which for a call chain such as `xs.asSequence()` followed
by `.count()` on a later line is the start of `xs`.

A synchronous operand of a suspend return runs once in the original function. This also preserves the JVM
class name of an anonymous object created by an inline function from another module. An erased result can
pass through the return unchanged, including the original boxed object.

A suspending operand, such as `suspend fun top(a: Int): Int = leaf(a)`, keeps its original tail call while the
mutant is inactive. The active path calls a coroutine helper that runs `leaf(a)` and then returns the constant. These
helpers are public static methods of one generated class per source file, named after the file's JVM class with
`$mutakt` appended (`HKt$mutakt` for `H.kt`). That class sits in the same package. User classes, objects,
interfaces and value classes therefore keep the members, nested classes and class file names of an ordinary build.
Helper names do not contain mutant IDs. A public inline function's expansion in another module can call the helper.
The receiver and arguments are still evaluated once, in order, in the original function. A helper in another class
cannot reach some operands without a new accessor in the user class. These are calls to `private`, `protected` or
local functions, `super` calls, field accesses and local class types. When the helper takes the whole operand, such
as a `try` expression, a local `var` it reads could change before that read. Mutakt records these returns as
`suspend_return`.

A suspend return that invokes an unrestricted inline callback can exit its caller. For example, in
`suspend inline fun forward(block: () -> Int) = block()`, moving `block()` to a coroutine helper would change a
non-local `return` inside the callback. Mutakt records the source location as `suspend_return` in `scope.tsv` when
the operand needs a reified type, callback or jump target that must stay in the caller and cannot be evaluated
there before the suspended call. A return operand that defines a lambda, local class or callable reference must also
keep the JVM identity of that declaration. When the call's arguments can be evaluated once in the caller with the
same boxing and casts, both paths use those values. For an external suspend inline call, Mutakt checks the JVM
inline template. It can retain a caller's return mutant for an immediate result or a tail delegate whose expansion
keeps its class references. A template that creates a caller-local anonymous class or coroutine lambda during a
suspending return can require a second expansion. Mutakt records that caller's return as `suspend_return`.
Other returns in the caller and in the inline function are considered independently.

Where they apply:

| Mutated | Not mutated |
|---|---|
| Functions, lambdas, getters, constructors, default arguments; the return values of `fun` functions and custom getters | `const val`; the results of lambdas |
| Property initializers, `init` blocks, and source arguments of plain, empty-body and overriding enum entries | Compiler-generated enum names, ordinals and entry arrays |
| Subjectless `when`, guard expressions, the case keys listed below, and ordinary comparisons such as a variable key or a `Long` subject | Compiler-generated joins (the `,` and guard links of a branch) and the arithmetic inside a constant switch key such as `BASE + 1` |
| Generated sources outside the build directory, such as a committed `src/generated` | Sources in the module's build directory (KSP, kapt, Wire output) |
| | Files, classes, functions, properties, local variables, parameters, statements and expressions marked `@Suppress("mutakt")`, with all they contain |
| | Mutation points of a function, lambda or initializer group beyond what fits in its JVM method (about 500, fewer if very long) |

A JVM method holds at most 64 KB of bytecode, so a function with more than 500 mutation points, or a very long one
with fewer, is mutated only up to what fits: its first points in source order get mutants and the rest stay as
written. The same applies to the property initializers and `init` blocks of one class, object or file, as they share
one method. When not even the first point fits, the function is not mutated at all. Lambdas, local functions and local or anonymous classes inside it are separate JVM methods and
classes, so they still get their own budget; only lambdas passed to inline functions are skipped with it.

A supported `when` key gets one `NegateEquality` per source occurrence, including each key of a comma-separated group
and each repeat of the same key. An `if`/`else if` chain that compares one value with constants, such as
`if (m == "GET" || m == "HEAD" || m == "OPTIONS")`, is the same subjectless `when` to the backend and keeps its switch
the same way.

- `Int`, `Char` and `UInt` constants (for example `0u`, `0x80000000u`, `UInt.MAX_VALUE`), including keys the compiler
  folds, such as `BASE + 1`. Operations inside such a constant switch key are not mutated separately.
- `String` and `String?` constants, including hash collisions such as `"Aa"` and `"BB"` and an explicit `null` key.
  Comparisons you join with `||` that the backend lowers to a switch keep that switch, and the `||` gets a
  `ReplaceLogical` of its own.
- Kotlin and Java enum entries, an explicit `null` key on a nullable enum, and runtime enum keys such as getters,
  `@JvmField` fields and companion properties. A failed guard continues to the next branch, including a repeated entry.
- `Float` and `Double` subjects with literal or dynamic keys, and `Float?`, `Double?` and `Any?` subjects. The
  mutant uses Kotlin's equality at the original static type. For primitive floating-point comparisons, `NaN`
  compares unequal to itself and `0.0 == -0.0`. A subject typed as `Any?` uses boxed equality.

The subject runs once, keys are evaluated in their original order, and a mutant changes only its own comparison. In
`1, 2 -> group`, flipping the second key still selects `group` for input `1` because the first key wins. Flipping
the first of two equal keys can reach the later one. When Java supplies `null` for a non-null subject, Kotlin's
original dispatch determines whether an ordinal read, a string hash or unboxing throws before a key runs.
Negating the matching key of an exhaustive enum can reach `NoWhenBranchMatchedException`.

An enum `when` with a runtime key evaluates each reached key and branch body at one call site. For example,
`via { h.key }` keeps its closure identity when its comparison is inverted. Kotlin still determines whether
the subject's ordinal must be read before any key. A nested integer switch in a branch result can therefore
keep its own key mutations even when a null enum subject must throw before that branch runs.

Kotlin compiles code after `if (count != null)` or `if (code == 404)` for a non-null `count` or `code`: it unboxes the
`Int`, reads an enum's ordinal or calls a member directly. Inverting such an equality would send `null` into that code
and throw `NullPointerException`, while the same edit made by hand compiles without the smart cast and returns, for
example, `"count=null"`. Mutakt therefore leaves an `==`/`!=` unmutated when either operand is a variable, a property
read on one (also through a receiver that is itself smart-cast or `!!`, such as `b.n` after `b == null` returned or
`b!!.n`, and through a safe call such as `b?.n`, which also counts its receivers: `s?.length == 3` reads `s`), a nullable
argument of a `Boolean` call such as `s.isNullOrEmpty()` (a contract can smart-cast it, and the IR does not record
contracts, so this holds for any such call), or a `val` alias of one (including a `when (x)` subject and an alias
initialized from a smart-cast value or `x!!`) that the same file smart-casts from a nullable to a non-null type. Two uses handle `null` like the edited source and do not count: a reference-typed value used as the
receiver of `?.` or `?:` (`s?.length`) and one placed in a string template (`"in:$s"`). The IR does not record which
check enabled a smart cast, so any such cast of that value counts, also one caused by a different check.
The check follows immutable aliases of safe calls and Boolean conditions, including a negated contract. A successful
safe cast such as `(x as? String) != null` can also narrow the type used to choose an overload, even if `x` was already
non-null. Mutakt records each skipped equality or Boolean negation in `scope.tsv` as `smart_cast_skipped` with its
operator, file, line and column.

Some top-level conditions create a class or expand an inline call where Kotlin still needs the original
condition to choose its dispatch. Mutakt records the affected comparisons in `scope.tsv` as
`dispatch_skipped`, with their file, line, column and reason. The other source operations in the branch
bodies remain eligible for mutation.

Enum entry arguments share the budget of the JVM initializer that executes them. Plain entries contribute to
the enum's static initializer. An argument evaluated by an entry subclass contributes to that subclass's
constructor. New keys and entry arguments can shift the numeric IDs of later mutations on recompilation.

Lambdas that are not inlined, local functions and local classes count on their own, since they compile to separate methods. Inlined lambdas count each copy made by an inline
function whose body is available; constant expressions that fold to one value count as one node. The compiler then warns
(`mutakt: function f partly mutated: 480 of 1000 mutation points fit safely in its JVM method; points from line 42
on are not mutated`, `lambda` instead of `function f` for lambdas, or `not mutated` when none fit). `-Werror` does
not turn this into an error. The compiler also writes `scope.tsv` next to the mutant catalog, a tab-separated
`kind  file  line  name  detail` table with rows of kind `operator` (enabled operators), `kotlin`, `source`,
`suppressed`, `size_limit` (code cut by a size limit), `suspend_return` (a return that requires its original context),
`dispatch_skipped` (an enum `when` comparison left as written),
`smart_cast_skipped` (a comparison or negation guarding a smart cast),
`eliminated` (an ID absent from all emitted classes),
`bytecode_fallback` (restored methods) and `partial` (surviving
copies of an inline mutation). The scope includes its format version, module and catalog digest. The compiler writes
`scope.sha256` last to bind the catalog and scope together. Gradle caches these files together for each compilation. The
warning shows only when `compileMutaktKotlin` runs, not when it is up to date or from the build cache.

`skipped_range` rows supplement these records. A suppressed declaration or expression has one-based inclusive
start and end line/column coordinates when its source offsets exist. For size limits and restored JVM methods,
each row spans consecutive source lines with affected mutation sites; gaps stay separate. A restored method can
have copies of the same site in another method, which the `partial` rows identify. Whole-file exclusions and
suppressions use the `source` row. The compiler catalog and scope can contain absolute source paths and stay
in the build directory. The run metadata points to the scope relative to the selected source project.

`@Suppress("mutakt")` on a function or class, or `@file:Suppress("mutakt")`, leaves it out by hand, with everything
inside and without a warning. On a property it leaves out the initializer, delegate, getter and setter; on a local
variable its initializer; on a parameter its default value. Later assignments are separate code and stay mutated.
On a line of its own before a statement it leaves out the whole statement. Followed by more code on the same line or
inside an expression, it applies, as Kotlin reads annotations, only to the operand right after it (Kotlin warns when
that is the left side of an assignment), so put the part in parentheses: `fun f(x: Int) = @Suppress("mutakt") (x - x)`
leaves out the subtraction and the return mutant of its value, the way to drop a mutant you have shown to be
equivalent. For expressions the compiler resolves `kotlin.Suppress` and its arguments, including import aliases,
type aliases and compile-time string constants. For example, `@Suppress(rule)` applies when `const val rule = "mutakt"`.
Each suppressed declaration or expression is a `suppressed` row of `scope.tsv`
(named `expression` for an expression). The annotation is also the way to exclude code intentionally. The Gradle
integration also checks generated JVM instructions after external
inline bodies have been expanded. If the initial estimate exceeds 65,535 bytes, Mutakt checks whether Kotlin's
optimizer can fit the instrumented method within the JVM limit. On a recognized compiler backend it runs the same
optimizer on a copy and checks the encoded size, allowing for wide constants and switch padding. If that check
cannot establish that the method fits, Mutakt restores the original method and prints the estimate.
The `bytecode_fallback` row records how many IDs the restoration removed.
After all classes have been generated, only IDs that disappeared in every copy are removed
from the catalog, including mutations in discarded inline arguments and constant-false branches. Outside the
constant and immutable-value cases above, static analysis can still leave a gate reachable only through another
mutant in the catalog. A test that misses a reachable mutation can also leave it `SURVIVED`.
If a restored method's switch survives elsewhere, its source location and restored method are recorded, and the
summary shows `partial` beside its verdict. The early source estimate can still conservatively
skip a method that would fit. Sources that already exceed the JVM limit without mutations must be reduced first.

A restored body can call code the compiler generated with a number, such as a lambda `f$lambda$1`, a lambda class or a
`$WhenMappings` class. Mutation can change that numbering. Before anything is published, mutakt compares each such
member the restored body uses with the member of the same name in the mutated class, instruction by instruction:
opcodes, operands, jump targets, exception handlers and `invokedynamic` bootstrap arguments, ignoring only line numbers,
stack frames and local variable names. A member that matches is checked in turn for the numbered members and classes it
calls. A member that carries mutants is first reduced with every mutation gate switched off: unreachable code and the
jumps over it are removed, and what is left must equal the original bytes, so a lambda whose mutants sit on stable operands
still matches and keeps them. If the compiler cannot verify a reference, compilation stops before publishing the
catalog and reports the restored method and the referenced member. This verification also applies when the CLI is
given only the original class directory. Splitting the function or applying `@Suppress("mutakt")` to it avoids this
fallback.

With `-Pmutakt=true`, mutakt runs before kotlinx.serialization, Compose, atomicfu and parcelize so their generated
copies carry the same mutants. Power-assert runs first to preserve the original operand diagrams; copies of one
source comparison then share the same mutant ID. This order is independent of the order in `plugins {}`.

## Limits

### Known limits

| Limit | What to do |
|---|---|
| Direct execution cannot apply every `test` setting ([list](#how-mutate-runs-your-tests)) | Use `mutakt { testExecution.set("gradle") }`; method filters (also `--tests`), categories, groups, hooks, finalizers (except JaCoCo and Kover reports), `onlyIf` and class splitting select it automatically; forced `"junit"` warns |
| On macOS, a process that left the test's process group with `setsid`, and on every OS a process started through another service (Docker, `systemd-run`, ssh, Windows task scheduler or WMI) | Stop it in the test; descendants are terminated automatically on Windows (Job Object) and Linux (subreaper) |
| A build that finishes writing some class files before mutakt copies them and others after can leave a copy that mixes two builds when each file was stable while it was checked; later changes no longer matter ([more](#how-mutate-runs-your-tests)) | Start `mutate` when no other build of the project runs |
| Files the tests read by path, absolute paths in classpath configuration other than the project files AGP's test config names, `-javaagent` jars with a manifest `Class-Path` or `Boot-Class-Path`, and `-javaagent`s that `@` argument files, `JAVA_TOOL_OPTIONS` or `doFirst` add are not copied and are read live ([more](#how-mutate-runs-your-tests)) | Do not build the project while `mutate` runs |
| On Linux and macOS, deleting `.gradle/mutakt/locks` while `mutate` prepares or publishes (before or after its runner), or together with `build/tmp/mutate`, lets another run start on the same files. The first run stops at its next lock check, within about a second, and fails without results ([more](#composite-builds)); until then it can still change the other run's working files. On Windows the held lock files cannot be deleted | Do not delete `.gradle` or run `clean` while a run is in progress |
| A cancelled `mutate` leaves the `java.io.tmpdir` of its unfinished runs until a later `mutate` on the same machine, and for good when the folder was not recorded ([above](#parallel-runs-opt-in)) | Run `mutate` again; delete unrecorded folders by hand |
| On Windows before 10 version 1809, or on file systems without that delete (some network shares), a run's `java.io.tmpdir` that holds hard links to read-only files stays | Clone with `--no-hardlinks`, or copy the files |
| A kill by a flaky test looks like any other ([more](#flaky-tests)) | Raise `failureRepeats`; recheck single mutants with `MUTAKT_MUTANT` |

### Artifact isolation

`mutakt=true` is a Gradle property, so it also comes from `gradle.properties`, `ORG_GRADLE_PROJECT_mutakt` or
`-Dorg.gradle.project.mutakt`. Do not put it in `gradle.properties`. In such a build:

- Production classes in `build/classes/kotlin/main`, ordinary JARs, `distZip` and `installDist` use unmutated code.
  The separate `mutakt` compilation is used by test compilation and execution, including copied inline bodies.
  When the test classpath includes another local Kotlin source set or the project's `java-test-fixtures` JAR,
  tests use a separately compiled copy of its Kotlin classes. Inline calls in those classes see the mutations.
  Gradle packages the fixture's original compilation into the test-fixtures JAR.
- `io.github.na2te:mutakt-runtime` (Java 8, no dependencies) is added only to the mutation compilation and tests.
  It is absent from the production POM. Your pinned kotlin-stdlib stays as it is.
- Maven and Ivy publish tasks of modules that apply mutakt fail with `mutakt: refusing to publish because this
  build has mutakt=true ...`, unless they publish to a file repository inside the root project's build directory,
  such as `build/repo` at the root for tests. This additional guard covers custom publications. Custom tasks must
  not package the test-only `build/classes/kotlin/mutakt` directory. `mutate` fails when `test` depends on a refused publication.

### Flaky tests

Each mutant runs the whole test suite. A failing run is repeated alone, `failureRepeats` times back to back
(default 2, 1 to 5), between control runs without mutants:

```kotlin
mutakt { failureRepeats = 2 }
```

Only a mutant whose every repeat reproduces the same failure identities and counts, with passing controls before
and after, is `KILLED`. A repeat that differs stops the repeating, the control after it still runs, and the mutant
is `UNSTABLE`. Persistent control failures stop the run. Each initially failing mutant costs `failureRepeats + 2`
suite executions, so a run executes `1 + M + K x (failureRepeats + 2)` suites for `M` mutants of which `K` fail
at first. The value is an input of `mutate` and is recorded in the [run metadata](#run-metadata).

Two kinds of flakiness can still make a kill wrong, and `failureRepeats` addresses them differently:

- A test that fails at random with probability `p` fails in the first run and in all `n` repeats of a mutant that
  should have survived with a probability of about `p^(n+1) (1-p)^2`. One repeat gives `p^2 (1-p)^2`; each further
  repeat multiplies the risk by `p`.
- A test whose result alternates (a passing run leaves state that makes the next run fail, and the failing run
  removes it) fails in every mutant run and passes in every control run, because the runs are laid out control,
  mutant, control, mutant. All mutants would be `KILLED`, a score of 100%, and running twice and comparing gives the
  same result. With `failureRepeats` of 2 or more the second repeat passes and the mutant is `UNSTABLE`.

Finite repeats cannot prove that a suite is free of flakiness: a test that fails with a period longer than the
repeats, or coincidentally in every repeat, can still produce a wrong `KILLED`. The report names failing tests.
For JVM exits without results, the runner keeps the last 64 KiB of combined output under the task's temporary
`crashes` directory (normally `build/tmp/mutate/crashes`). A task keeps at most 16 such files (1 MiB total).
This raw output can include sensitive data. The report references each retained local file. A retry retires
that mutant's previous tail, and a fresh execution clears prior tails. These temporary files stay on the machine
where the tests ran. The working `baseline.log` keeps the full output of the most recent run without mutants.
Re-check a suspicious mutant with `MUTAKT_MUTANT`
([reading the results](#reading-the-results)). A flaky failure in the first run without mutants stops `mutate`. A
recovered control failure during failure verification makes that mutant `UNSTABLE`; recovery checks after interrupted
runs follow the policy under [time limits](#time-limits). Each repeat has the time limit of
[time limits](#time-limits) for repeated mutant runs, relative to the control run before it.

### Architecture rules (ArchUnit)

In mutated builds every mutation point calls `dev.mutakt.runtime.MutantSwitch.isGeneratedMutantActive`. Rules that allow
only listed packages (`onlyDependOnClassesThat().resideInAnyPackage(...)`,
`noClasses()...resideOutsideOfPackages(...)`) then fail the run without mutants. Layer rules limited to your
layers or packages, and cycle rules, still pass. The rule only sees the mutation calls when it reads the mutated
classes: in a mutated build they come first on the test classpath, and ArchUnit's `importPackages` reads the later,
original copy of a class that is on the classpath twice, so such a rule passes. When the run without mutants fails with an "Architecture
Violation" that names `dev.mutakt.runtime.MutantSwitch`, `mutate` says so. Either allow the runtime package:

```kotlin
classes().that().resideInAPackage("app..")
    .should().onlyDependOnClassesThat()
    .resideInAnyPackage("app..", "java.lang..", "kotlin..", "org.jetbrains.annotations..", "dev.mutakt.runtime..")
```

or leave architecture tests out of mutated builds. They cannot kill a mutant anyway, since every run has the same
bytecode. Tag them (`@Tag("architecture")`) and exclude the tag when mutating:

```kotlin
tasks.test {
    useJUnitPlatform {
        if (providers.gradleProperty("mutakt").orNull == "true") excludeTags("architecture")
    }
}
```

Both variants are checked in `ArchitectureRulesTest`. Allowing the runtime package does not hide real violations:
a dependency of your code on another package still fails `test` and `mutate`, and no hint about `MutantSwitch` is
printed for it.

### Dependency locking

One lockfile serves regular and `-Pmutakt=true` builds, including with `LockMode.STRICT`. mutakt's runtime, compiler
plugin and runner live in configurations of their own with locking turned off, so no configuration of yours gets a
`io.github.na2te:mutakt-*` entry, whether mutakt is applied in `plugins { }`, applied late with `apply(plugin = ...)`
after a locked configuration was resolved, or you replace `dependencyLocking.ignoredDependencies` with `set(...)`. Its
separate mutation compilation follows the original configurations' resolved versions without adding configurations
to the lockfile. A module that does not apply mutakt but depends on one that does keeps its lockfile as is.

mutakt adds the mutation runtime to the test classpath directly, so `-Pmutakt=true` tests need Gradle: running them
from an IDE source set classpath without Gradle does not find `MutantSwitch`. Apply mutakt before resolving the test
configurations of the module.

### Composite builds

The `mutate` tasks of one build take turns, and so do those of builds joined with `includeBuild` in one invocation
(for example `./gradlew mutate :lib:mutate --parallel`). A `mutate` that finds another build's `mutate` running in the
same Gradle daemon prints "waiting for the mutate task of another build in this composite build to finish" and
starts when it ends. The lock file `mutakt/locks/build-tree-<pid>.lock` in the Gradle user home belongs to the daemon
process and is not deleted. A `test` task in the same invocation, or another Gradle invocation, can still overlap: run
`mutate` alone. Jars of included builds are copied with the rest of the test classpath before the run, so rebuilding them during the run does
not change the verdicts.

Two runners never work on the same module's `build/tmp/mutate` at once, whether started from two terminals, from an
included build that is also run on its own, or by hand (a runner started by hand takes the same locks when it is
given the same `--root-dir` and `--work-dir` as `mutate`). A `mutate` started while another run uses those working
files fails before its task deletes or writes any of them, and so does one started while the runner of a stopped build
is still ending. Gradle itself may still delete the last published `build/mutakt/report.tsv` before the task starts
when it has no record of it (the first `mutate`, or after `.gradle` was deleted). That never affects the running
`mutate`, which deleted that report when it started and writes a new one only when it has judged every mutant.
The locks are files in `.gradle/mutakt/locks` under the build's root directory, which `clean` does not remove; the
operating system releases them when a process ends, even a killed one. They only coordinate `mutate` runs: compiling,
`test` or another build of the project are not blocked and can still change the classes a run is using (see
[Known limits](#known-limits)).

On Windows a held lock file cannot be deleted. On Linux and macOS it can, by deleting `.gradle` or with `clean`, which
removes the runner's lock in `build/tmp/mutate`. While a runner runs, the lock left in the other place still refuses a
second `mutate` or a runner started by hand with the same `--root-dir`. While `mutate` prepares or publishes, before or
after its runner, or when both places are deleted, a second run can take new locks of the same names. A run therefore
checks that its lock files are still the files it locked: every quarter second while its runner runs, before it starts
the runner, and before it writes a verdict or publishes results. When one was deleted or replaced, it stops its test
JVMs, judges no further mutants, publishes nothing (or withdraws what it had just published) and fails with
`mutakt: the lock file ... was deleted or replaced ...`, because another run may have started on the same files. Run
`mutate` again when no other run is using the project.

### Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `mutakt: tests fail without any mutant` | Read `baseline.log`. Check test state, architecture rules and time limits; if forcing direct JUnit execution, enable Gradle execution for task hooks and splitting |
| `mutakt: the test JVM ended without reporting results` and an `OutOfMemoryError` in the log | `mutate` runs all test classes in one JVM, so a heap sized for part of them can run out. Raise it for `mutate` alone: `tasks.named<dev.mutakt.gradle.MutateTask>("mutate") { testJvmArgs.add("-Xmx2g") }` |
| Tests with `@Timeout`, `withTimeout` or deadlines fail only under `mutate` | Mutated code is slower even with no mutant on, about 10× in comparison-heavy code. Raise the limits or leave those tests out by tag |
| `mutakt runner failed` with a `FileNotFoundException` that shows `?` (Windows) | The project path has characters outside the Windows code page. Gradle's `test` has the same limit |
| `Cannot access ... it is internal` in `compileTestKotlin` | The build directory path contains a comma. A Kotlin limit, with or without mutakt: move `layout.buildDirectory` |

## Modules

How the pieces fit together (Korean): [docs/ARCHITECTURE.ko.md](docs/ARCHITECTURE.ko.md)

| Module | Purpose |
|---|---|
| `runtime` | The switch instrumented code reads at each mutation point |
| `compiler-plugin` | Inserts mutants into the IR and writes the mutant catalog |
| `runner` | Runs mutant tests, verifies failures with repeat and control runs, and records each verdict |
| `gradle-plugin` | Wires the compiler plugin into builds and adds the `mutate` task |
