# mutakt

Mutation testing for Kotlin and Android, built as a Kotlin compiler plugin.

Existing JVM tools mutate bytecode, so on Kotlin they also mutate code the compiler
generated (null checks, data class members, coroutine state machines, Compose
`$changed` masks) and flood reports with mutants no test can kill. mutakt mutates
the IR before lowering, so only code you wrote is touched.

All mutants are compiled into one build ("mutant schemata"):

```kotlin
if (isMutantActive(17)) a >= b else a < b
```

A runner switches the active mutant between test runs, so there is no
recompilation per mutant — and the same APK can be used for on-device tests.

## Status

Early development. Not published yet.

## Modules

| Module | Purpose |
|---|---|
| `runtime` | The switch instrumented code reads at each mutation point |
