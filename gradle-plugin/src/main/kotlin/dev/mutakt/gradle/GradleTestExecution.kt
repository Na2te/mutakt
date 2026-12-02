package dev.mutakt.gradle

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.GradleException
import org.gradle.api.internal.GradleInternal
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.Test
import org.gradle.execution.selection.BuildTaskSelector
import org.gradle.internal.build.BuildStateRegistry
import org.gradle.internal.event.AnonymousListenerBroadcast
import org.gradle.util.internal.NameMatcher
import java.io.File
import java.nio.file.Files

/** 필터/훅/클래스 분할이 있으면 실제 Test 태스크를 돌리고, 단순한 스위트에는 빠른 Launcher 실행을 유지함. */
internal fun configureGradleTestExecution(
    project: Project,
    mutate: TaskProvider<MutateTask>,
    testTask: TaskProvider<Test>,
    extension: MutaktExtension,
    preferGradle: Boolean = false,
) {
    mutate.configure { task ->
        task.requestedExecutionMode.set(extension.testExecution)
        task.directFrameworkProblem.set(project.provider {
            val test = testTask.get()
            val mode = extension.testExecution.get()
            val checkAdapter = mode == "junit" || (mode == "auto" && !preferGradle)
            if (test.dryRun.get()) null else directFrameworkProblem(test, checkAdapter)
        })
        task.directFrameworkProblem.finalizeValueOnRead()
        val testListeners = project.objects.property(Boolean::class.java).value(project.provider {
            testListenersRequireGradle(testTask.get())
        })
        task.testExecutionSettings.set(project.provider {
            nativeOnlySettings(project, testTask.get(), task.directFrameworkProblem.orNull, testListeners.get())
        })
        // TestNG의 `auto`는 실행할 때 테스트 클래스 파일을 보고 Gradle 실행 방식으로 바꿀 수 있음(MutateTask.runsGradleTest).
        task.autoTestNG.set(project.provider {
            extension.testExecution.get() == "auto" && testTask.get().options is org.gradle.api.tasks.testing.testng.TestNGOptions
        })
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
            // Settings-declared builds will be included again when the nested build reads settings.
            entries("includedBuild", project.gradle.startParameter.includedBuilds.map { it.absolutePath })
            // `test --tests Weak mutate`처럼 명령줄로 고른 테스트. 중첩 빌드의 `test`에 같은 선택을 넣음(`mutakt-selection.init.gradle`).
            entries("commandLineTestPattern", commandLineTestPatterns(test))
            val prepared = linkedSetOf<Task>()
            fun collect(task: Task) {
                if (prepared.add(task)) task.taskDependencies.getDependencies(task).forEach(::collect)
            }
            test.classpath.buildDependencies.getDependencies(test).forEach(::collect)
            test.testClassesDirs.buildDependencies.getDependencies(test).forEach(::collect)
            val exclusions = prepared.filter { it.project.rootDir == project.rootDir }.mapTo(sortedSetOf()) { it.path }
            // Kover의 보고서·검증 태스크는 일반 `test`의 커버리지 파일을 읽음. 변이 실행의 커버리지는 다른 파일에 쌓여
            // 중첩 빌드에서 돌면 빈 커버리지로 검증이 실패함. JaCoCo 보고서처럼 중첩 빌드에서 뺌.
            test.finalizedBy.getDependencies(test).filter { isKoverTask(it) && it.project.rootDir == project.rootDir }.mapTo(exclusions) { it.path }
            // 실행할 때 Gradle 실행 방식으로 바뀔 수 있으면 그 방식의 설정도 미리 넣음. 직접 실행은 이 값을 쓰지 않음.
            exclusions.addAll(nestedInvocation(project, test, task.useGradleTest.get() || task.autoTestNG.get(), settings))
            entries("excludedTask", exclusions.toList())
            settings
        })
        task.gradleTestSettings.finalizeValueOnRead()
        task.gradleBuildFiles.from(gradleBuildFiles(project))
        task.gradleInitScripts.from(gradleInitScripts(project))
        // The dependency graph is built after user configuration, including late Test input registrations.
        val configurationCache = project.gradle.startParameter.isConfigurationCacheRequested
        task.dependsOn(java.util.concurrent.Callable {
            // Gradle clears the task's listeners after running test. Capture them before 'test mutate' executes either task.
            testListeners.finalizeValue()
            task.testValueInputs.bind(testTask.get(), configurationCache)
        })
        task.outputs.upToDateWhen { current -> (current as MutateTask).canReuseTestResult() }
        task.outputs.doNotCacheIf("nested Test inputs are discovered during execution, or test conditions require reevaluation") { current ->
            (current as MutateTask).runsGradleTest.get() || !current.canReuseTestResult()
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
    !(useGradleTest.get() && "onlyIf" in testExecutionSettings.get()) &&
        UNTRACKED_VALUE !in testValueHashes.values && (!runsGradleTest.get() || nestedInputsUnchanged())

/**
 * 직접 JUnit 실행이 따르지 못하고 `test` 태스크를 돌려야 지켜지는 설정의 이름. 비어 있으면 직접 실행으로 충분함.
 * 순서는 고정이라 로그와 경고가 같은 글이 됨.
 */
private fun nativeOnlySettings(project: Project, test: Test, frameworkProblem: String?, testListeners: Boolean): List<String> {
    // mutakt와 JaCoCo 플러그인이 더하는 doFirst 동작은 직접 실행이 이미 대신함. Kover의 doFirst는 일반 커버리지 파일을
    // 지우기만 함. 변이 실행의 Kover 에이전트는 다른 파일에 써서 직접 실행에 그 동작이 필요 없음.
    val knownActions = 1 + (if (project.providers.gradleProperty("mutakt").orNull == "true") 1 else 0) +
        (if (project.plugins.hasPlugin("jacoco")) 1 else 0)
    return buildList {
        frameworkProblem?.let(::add)
        if (testListeners) add("test task listeners")
        if (test.forkEvery > 0) add("forkEvery")
        if (test.maxParallelForks > 1) add("maxParallelForks")
        if (test.actions.count { !isKoverAction(it) } > knownActions) add("doFirst/doLast actions")
        if (test.filter.includePatterns.isNotEmpty() || test.filter.excludePatterns.isNotEmpty() ||
            commandLineTestPatterns(test).isNotEmpty()) add("filter")
        // JaCoCo 리포트는 중첩 빌드가 이미 꺼서(init script) 직접 실행에서 빠져도 같음. Kover 보고서·검증도 중첩 빌드에서 뺌.
        val finalizers = test.finalizedBy.getDependencies(test)
            .filterNot { it is org.gradle.testing.jacoco.tasks.JacocoReportBase || isKoverTask(it) }.map { it.path }.sorted()
        if (finalizers.isNotEmpty()) add("finalizedBy (${finalizers.joinToString(", ")})")
        if (hasOnlyIfConditions(test) != false) add("onlyIf")
    }
}

/** Gradle exposes listener registration and removal, but no public getter for the task's current subscriptions. */
internal fun testListenersRequireGradle(test: Test): Boolean = runCatching {
    val type = AbstractTestTask::class.java
    val fields = type.declaredFields.associateBy { it.name }
    fun registered(name: String): Boolean {
        val field = fields["${name}Subscriptions"]
        if (field != null) {
            // Gradle 8.4+ stores listener objects and Groovy callback dispatches together, including beforeTest/afterSuite.
            val subscriptions = field.apply { isAccessible = true }.get(test)
            val listeners = subscriptions.javaClass.getDeclaredField("subscribedListeners").apply { isAccessible = true }
            return (listeners.get(subscriptions) as Collection<*>).isNotEmpty()
        }
        // In 8.3 the anonymous broadcaster always has one forwarding dispatch plus any task-local listeners.
        val broadcasterField = fields.getValue("${name}Broadcaster").apply { isAccessible = true }
        val broadcaster = broadcasterField.get(test) as AnonymousListenerBroadcast<*>
        return broadcaster.size() != 1
    }
    registered("testListener") || registered("testOutputListener") ||
        (type.methods.any { it.name == "addTestMetadataListener" } && registered("testMetadataListener"))
}.getOrDefault(true) // An unknown Gradle layout must run the actual Test task.

/**
 * 명령줄 `--tests`로 [test]에 넣은 패턴. 정렬해 둠. Gradle 내부 API(`DefaultTestFilter.getCommandLineIncludePatterns`)라
 * 반사로 읽고, 읽지 못하면 없는 것으로 봄.
 *
 * 빌드 스크립트의 `filter` 패턴과 따로 저장되고 둘 다에 맞는 테스트만 돎. 명령줄에는 제외 패턴이 없음.
 */
internal fun commandLineTestPatterns(test: Test): List<String> = runCatching {
    val patterns = test.filter.javaClass.getMethod("getCommandLineIncludePatterns").invoke(test.filter) as Collection<*>
    patterns.map { it.toString() }.sorted()
}.getOrDefault(emptyList())

/** Kover 플러그인의 태스크(`koverVerify`, `koverHtmlReport` 등)인지. Gradle이 만든 하위 클래스도 Kover 패키지의 클래스를 상속함. */
internal fun isKoverTask(task: Task): Boolean =
    generateSequence<Class<*>>(task.javaClass) { it.superclass }.any { it.name.startsWith("kotlinx.kover.") }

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

/** 빌드 스크립트·설정으로 보는 파일 이름. 버전 카탈로그(`*.toml`)도 포함함. */
private val BUILD_SCRIPT = Regex(""".*\.gradle(\.kts)?|gradle\.properties|.*\.toml""")

/** Gradle이 `init.d`에서 읽는 init script 이름. */
private val INIT_SCRIPT = Regex(""".*\.gradle(\.kts)?""")

/**
 * `mutate`의 입력인 이 빌드의 스크립트·설정 파일. 모두 파일 하나하나로 넘김.
 *
 * - 각 프로젝트의 빌드 파일과 프로젝트 디렉터리 아래 어디에 있든 스크립트·`gradle.properties`·버전 카탈로그. 루트에서는
 *   settings 파일과 `gradle/` 아래 파일도 여기 듦. `apply(from = "config/optional/defaults.gradle")`처럼 하위 폴더에 두고
 *   읽는 스크립트도 들어감. 어디서 읽는지는 알 수 없어 그 자리의 스크립트를 모두 넣음.
 * - buildSrc와 이 빌드에 묶인 다른 빌드(`includeBuild`, build-logic)의 스크립트와 `src` 아래 파일.
 * - Gradle 사용자 홈과 Gradle 설치의 `gradle.properties`. 프로젝트의 것처럼 구성 단계 값(`providers.gradleProperty`)이 되어
 *   `doFirst` 등에서 `test`를 바꿀 수 있고 중첩 빌드도 같은 파일을 읽음. 없는 파일도 넣어 나중에 생기면 다시 돎.
 *
 * 루트 디렉터리 전체를 파일 트리로 넘기면 안 됨. 빌드 디렉터리를 옮긴 다른 모듈의 출력이 트리 안에 들어 Gradle이 선언하지
 * 않은 의존으로 멈추고, 읽을 수 없는 디렉터리(root 소유 볼륨 등)에서 `AccessDeniedException`으로 멈춤. 그래서 직접 훑어
 * 모든 프로젝트의 실제 빌드 디렉터리(`layout.buildDirectory`를 옮겼으면 옮긴 곳)와 `build`라는 디렉터리, `.`으로 시작하는
 * 디렉터리, `node_modules`, 읽을 수 없는 디렉터리를 건너뜀([buildLogicFiles]).
 *
 * 프로젝트 밖에 두고 읽는 스크립트는 알 수 없어 빠짐.
 */
private fun gradleBuildFiles(project: Project): Provider<List<File>> = project.providers.of(BuildFileList::class.java) { spec ->
    spec.parameters.explicit.set(project.provider {
        val properties = listOfNotNull(project.gradle.gradleUserHomeDir, project.gradle.gradleHomeDir).map { File(it, "gradle.properties") }
        project.rootProject.allprojects.map { it.buildFile.path } + properties.map { it.path }
    })
    spec.parameters.shallowDirs.set(emptyList())
    spec.parameters.shallowPattern.set(BUILD_SCRIPT.pattern)
    spec.parameters.scriptDirs.set(project.provider { project.rootProject.allprojects.map { it.projectDir.path } })
    spec.parameters.skippedDirs.set(project.provider {
        project.rootProject.allprojects.map { it.layout.buildDirectory.get().asFile.path }
    })
    spec.parameters.deepDirs.set(project.provider {
        val dirs = linkedSetOf(File(project.rootDir, "buildSrc"))
        // 플러그인을 대는 빌드(pluginManagement의 includeBuild)는 `Gradle.includedBuilds`에 없을 수 있어 빌드 트리의 목록을 씀.
        // 내부 API라 읽지 못하면 buildSrc만 봄.
        runCatching {
            val registry = (project.gradle as GradleInternal).services.get(BuildStateRegistry::class.java)
            val root = registry.rootBuild.buildRootDir
            registry.visitBuilds { build ->
                // 루트 빌드는 이 빌드에 빌드 로직을 대지 않음. 이 빌드가 묶인 빌드일 때 그 모듈 소스까지 훑지 않게 뺌.
                if (build.buildRootDir != project.rootDir && build.buildRootDir != root) dirs += build.buildRootDir
            }
        }
        dirs.map { it.path }
    })
}.map { paths -> paths.map(::File) }

/**
 * 이 빌드가 읽는 init script. `-I`로 넘긴 파일과 Gradle이 스스로 찾는 Gradle 사용자 홈의 `init.gradle(.kts)`, 사용자 홈과
 * Gradle 설치의 `init.d` 안 스크립트임. 없는 파일도 넣어 나중에 생기면 다시 돎.
 */
private fun gradleInitScripts(project: Project): Provider<List<File>> = project.providers.of(BuildFileList::class.java) { spec ->
    val start = project.gradle.startParameter
    val userHome = project.gradle.gradleUserHomeDir
    val passed = start.initScripts.map { if (it.isAbsolute) it else File(start.currentDir, it.path) }
    spec.parameters.explicit.set((passed + File(userHome, "init.gradle") + File(userHome, "init.gradle.kts")).map { it.path })
    spec.parameters.shallowDirs.set(
        listOfNotNull(File(userHome, "init.d"), project.gradle.gradleHomeDir?.let { File(it, "init.d") }).map { it.path },
    )
    spec.parameters.shallowPattern.set(INIT_SCRIPT.pattern)
    spec.parameters.scriptDirs.set(emptyList())
    spec.parameters.skippedDirs.set(emptyList())
    spec.parameters.deepDirs.set(emptyList())
}.map { paths -> paths.map(::File) }

/**
 * 디렉터리를 읽어 만드는 입력 파일 목록.
 *
 * 구성 캐시를 저장할 때 플러그인 코드가 디렉터리를 읽으면 Gradle이 그 디렉터리를 구성 입력으로 삼음. 그러면 프로젝트
 * 디렉터리에 `build`만 생겨도 저장한 구성을 다시 쓰지 못함. ValueSource 안에서 읽으면 구성 입력은 이 목록 값뿐이라 목록이
 * 바뀔 때만 다시 구성함.
 */
internal abstract class BuildFileList : ValueSource<List<String>, BuildFileList.Parameters> {
    interface Parameters : ValueSourceParameters {
        /** 있든 없든 그대로 넣을 파일. 없던 파일이 생기면 다시 돌게 함. */
        val explicit: ListProperty<String>

        /** 바로 아래에서 [shallowPattern]에 맞는 파일만 넣을 디렉터리. */
        val shallowDirs: ListProperty<String>
        val shallowPattern: Property<String>

        /** 아래 모든 깊이에서 빌드 스크립트·설정 파일만 넣을 디렉터리. [skippedDirs]는 건너뜀. */
        val scriptDirs: ListProperty<String>
        val skippedDirs: ListProperty<String>

        /** [buildLogicFiles]로 `src` 아래 모든 파일까지 훑을 디렉터리. */
        val deepDirs: ListProperty<String>
    }

    override fun obtain(): List<String> {
        val pattern = Regex(parameters.shallowPattern.get())
        val files = linkedSetOf<File>()
        parameters.explicit.get().mapTo(files, ::File)
        for (dir in parameters.shallowDirs.get()) {
            files += File(dir).listFiles().orEmpty().filter { it.isFile && pattern.matches(it.name) }.sortedBy { it.name }
        }
        files += buildLogicFiles(parameters.scriptDirs.get().map(::File), sources = false, skipped = parameters.skippedDirs.get().map(::File))
        for (dir in parameters.deepDirs.get()) files += buildLogicFiles(listOf(File(dir)))
        return files.map { it.path }
    }
}

/**
 * [dirs] 아래의 스크립트·설정 파일. [sources]가 참이면 `src` 아래의 모든 파일도 넣음(빌드 로직).
 *
 * `src` 밖의 `build`, `.`으로 시작하는 디렉터리(`.gradle`, `.git` 등), `node_modules`, [skipped]는 들어가지 않음. 읽을 수
 * 없는 디렉터리와 심볼릭 링크는 건너뜀. Windows 정션처럼 링크로 보이지 않는 고리와 [dirs]끼리 겹친 곳은 한 번 본 디렉터리로 끊음.
 */
internal fun buildLogicFiles(dirs: List<File>, sources: Boolean = true, skipped: List<File> = emptyList()): List<File> {
    val found = mutableListOf<File>()
    val visited = skipped.mapNotNullTo(hashSetOf<String>()) { runCatching { it.canonicalPath }.getOrNull() }
    fun visit(current: File, inSources: Boolean) {
        val real = runCatching { current.canonicalPath }.getOrNull() ?: return
        if (!visited.add(real)) return
        val children = current.listFiles() ?: return
        for (child in children.sortedBy { it.name }) {
            if (Files.isSymbolicLink(child.toPath())) continue
            if (child.isDirectory) {
                val ignored = child.name.startsWith(".") || child.name == "node_modules" || (!inSources && child.name == "build")
                if (!ignored) visit(child, inSources || (sources && child.name == "src"))
            } else if (child.isFile && (inSources || BUILD_SCRIPT.matches(child.name))) {
                found += child
            }
        }
    }
    for (dir in dirs) visit(dir, false)
    return found
}
