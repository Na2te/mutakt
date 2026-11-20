package dev.mutakt.gradle

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.GradleException
import org.gradle.api.internal.GradleInternal
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.execution.selection.BuildTaskSelector
import org.gradle.util.internal.NameMatcher
import java.io.File

/** 필터/훅/클래스 분할이 있으면 실제 Test 태스크를 돌리고, 단순한 스위트에는 빠른 Launcher 실행을 유지함. */
internal fun configureGradleTestExecution(
    project: Project,
    mutate: TaskProvider<MutateTask>,
    testTask: TaskProvider<Test>,
    extension: MutaktExtension,
    preferGradle: Boolean = false,
) {
    mutate.configure { task ->
        task.directFrameworkProblem.set(project.provider {
            val test = testTask.get()
            val mode = extension.testExecution.get()
            val checkAdapter = mode == "junit" || (mode == "auto" && !preferGradle)
            if (test.dryRun.get()) null else directFrameworkProblem(test, checkAdapter)
        })
        task.directFrameworkProblem.finalizeValueOnRead()
        task.testExecutionSettings.set(project.provider { nativeOnlySettings(project, testTask.get(), task.directFrameworkProblem.orNull) })
        task.useGradleTest.set(project.provider {
            when (val mode = extension.testExecution.get()) {
                "gradle" -> true
                "junit" -> false
                "auto" -> preferGradle || task.testExecutionSettings.get().isNotEmpty()
                else -> error("mutakt: testExecution must be auto, gradle or junit, but was $mode")
            }
        })
        task.gradleTestSettings.set(project.provider {
            val test = testTask.get()
            val settings = linkedMapOf(
                "gradleHome" to project.gradle.gradleHomeDir!!.path,
                "gradleUserHome" to project.gradle.gradleUserHomeDir.path,
                "gradleJava" to File(System.getProperty("java.home"), "bin/java").absolutePath,
                "projectDir" to project.rootDir.path,
                "testTask" to test.path,
            )
            fun entries(name: String, values: List<String>) {
                settings["$name.count"] = values.size.toString()
                values.forEachIndexed { index, value -> settings["$name.$index"] = value }
            }
            entries("projectProperty", project.gradle.startParameter.projectProperties.map { (key, value) -> "$key=$value" })
            entries("systemProperty", project.gradle.startParameter.systemPropertiesArgs
                .filterKeys { it != "org.gradle.daemon.registry.base" && it != "mutakt.test.configuration" }
                .map { (key, value) -> "$key=$value" })
            entries("initScript", project.gradle.startParameter.initScripts.map { it.path })
            val prepared = linkedSetOf<Task>()
            fun collect(task: Task) {
                if (prepared.add(task)) task.taskDependencies.getDependencies(task).forEach(::collect)
            }
            test.classpath.buildDependencies.getDependencies(test).forEach(::collect)
            test.testClassesDirs.buildDependencies.getDependencies(test).forEach(::collect)
            val exclusions = prepared.filter { it.project.rootDir == project.rootDir }.mapTo(sortedSetOf()) { it.path }
            exclusions.addAll(nestedInvocation(project, test, task.useGradleTest.get(), settings))
            entries("excludedTask", exclusions.toList())
            settings
        })
        task.gradleTestSettings.finalizeValueOnRead()
        task.gradleBuildFiles.from(project.fileTree(project.rootDir) { tree ->
            tree.include("**/*.gradle", "**/*.gradle.kts", "**/gradle.properties", "gradle/*.toml")
            tree.exclude("**/build/**", "**/.gradle/**", "**/.git/**")
        })
        // The dependency graph is built after user configuration, including late Test input registrations.
        val configurationCache = project.gradle.startParameter.isConfigurationCacheRequested
        task.dependsOn(java.util.concurrent.Callable { task.testValueInputs.bind(testTask.get(), configurationCache) })
        task.outputs.upToDateWhen { current -> (current as MutateTask).canReuseTestResult() }
        task.outputs.doNotCacheIf("test execution conditions or values must be evaluated again") { current ->
            !(current as MutateTask).canReuseTestResult()
        }
    }
}

/** Use the outer Gradle's own project and task selection, including abbreviation and composite-build rules. */
private fun nestedInvocation(project: Project, test: Test, native: Boolean, settings: MutableMap<String, String>): Set<String> {
    val local = project.gradle as GradleInternal
    val outer = local.root
    val start = outer.startParameter
    if (native && start.isOffline) settings["offline"] = "true"
    val excluded = linkedSetOf<String>()
    var warn = false
    for (name in start.excludedTaskNames) {
        try {
            val selector = outer.services.get(BuildTaskSelector::class.java)
            val filter = selector.resolveExcludedTaskName(outer.owner, name)
            if (local != outer) {
                if (filter.build != local.owner) continue
                // Resolving tasks through the build tree here re-enters the included build's lifecycle.
                // Gradle already resolved the build prefix. Match its remaining qualified path locally.
                val path = name.trimStart(':').split(':').drop(local.identityPath.segmentCount())
                require(path.isNotEmpty()) { "missing task name in $name" }
                val owner = path.dropLast(1).fold(project.rootProject) { parent, part ->
                    NameMatcher().find(part, parent.childProjects) ?: error("ambiguous or unknown project '$part'")
                }
                val taskName = NameMatcher().find(path.last(), owner.tasks.names) ?: error("ambiguous or unknown task '$name'")
                val qualified = owner.absoluteProjectPath(taskName)
                if (qualified == test.path) warn = true else if (native) excluded.add(qualified)
                continue
            }
            val selectsTest = filter.build == local.owner && !filter.filter.isSatisfiedBy(test)
            warn = warn || selectsTest
            if (!native) continue
            if (!selectsTest) {
                // Let the nested Gradle interpret the original selector from the same default project.
                excluded.add(name)
                if (!name.startsWith(':')) settings["projectDir"] = start.currentDir.path
            } else {
                // A selector such as "-x test" can match siblings as well as this run's backing task.
                selector.resolveTaskName(null, null, outer.owner, name).tasks
                    .filter { it != test && it.project.rootDir == project.rootDir }
                    .mapTo(excluded) { it.path }
            }
        } catch (failure: RuntimeException) {
            throw GradleException("mutakt: cannot resolve excluded task '$name' for ${test.path}; " +
                "use an absolute task path including its build and project names", failure)
        }
    }
    if (warn) project.logger.warn("mutakt: the outer build excludes ${test.path}; explicitly requested mutation testing still uses that test task")
    return excluded
}

private fun MutateTask.canReuseTestResult(): Boolean =
    !(useGradleTest.get() && "onlyIf" in testExecutionSettings.get()) && UNTRACKED_VALUE !in testValueHashes.values

/**
 * 직접 JUnit 실행이 따르지 못하고 `test` 태스크를 돌려야 지켜지는 설정의 이름. 비어 있으면 직접 실행으로 충분함.
 * 순서는 고정이라 로그와 경고가 같은 글이 됨.
 */
private fun nativeOnlySettings(project: Project, test: Test, frameworkProblem: String?): List<String> {
    // mutakt와 JaCoCo 플러그인이 더하는 doFirst 동작은 직접 실행이 이미 대신함.
    val knownActions = 1 + (if (project.providers.gradleProperty("mutakt").orNull == "true") 1 else 0) +
        (if (project.plugins.hasPlugin("jacoco")) 1 else 0)
    return buildList {
        frameworkProblem?.let(::add)
        if (test.forkEvery > 0) add("forkEvery")
        if (test.maxParallelForks > 1) add("maxParallelForks")
        if (test.actions.size > knownActions) add("doFirst/doLast actions")
        if (test.filter.includePatterns.isNotEmpty() || test.filter.excludePatterns.isNotEmpty()) add("filter")
        // JaCoCo 리포트는 중첩 빌드가 이미 꺼서(init script) 직접 실행에서 빠져도 같음.
        val finalizers = test.finalizedBy.getDependencies(test)
            .filterNot { it is org.gradle.testing.jacoco.tasks.JacocoReportBase }.map { it.path }.sorted()
        if (finalizers.isNotEmpty()) add("finalizedBy (${finalizers.joinToString(", ")})")
        if (hasOnlyIfConditions(test) != false) add("onlyIf")
    }
}

/**
 * [task]에 사용자가 더한 `onlyIf` 조건이 있는지. Gradle 내부 API인 `getOnlyIf`를 반사로 읽어서 읽지 못하면 `null`(모름)임.
 * 확인할 수 없으면 실제 테스트 태스크에서 다시 평가함.
 *
 * Gradle은 모든 태스크에 `enabled`를 확인하는 조건을 `AbstractTask`에서 늘 하나 넣어 둠. 그래서 조건이 둘 이상이고 그중
 * `AbstractTask`가 만든 것이 아닌 조건이 있어야 더한 것이 있음.
 */
internal fun hasOnlyIfConditions(task: Task): Boolean? = runCatching {
    val onlyIf = task.javaClass.getMethod("getOnlyIf").apply { isAccessible = true }.invoke(task) ?: return@runCatching null
    val raw = onlyIf.javaClass.getMethod("getSpecs").apply { isAccessible = true }.invoke(onlyIf)
    val specs: List<Any?> = when {
        raw is Collection<*> -> raw.toList()
        raw != null && raw.javaClass.isArray -> (0 until java.lang.reflect.Array.getLength(raw)).map { java.lang.reflect.Array.get(raw, it) }
        else -> return@runCatching null
    }
    specs.size > 1 && specs.any { it != null && !it.javaClass.name.startsWith("org.gradle.api.internal.AbstractTask") }
}.getOrNull()
