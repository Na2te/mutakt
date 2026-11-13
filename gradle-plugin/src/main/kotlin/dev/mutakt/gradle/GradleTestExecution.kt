package dev.mutakt.gradle

import org.gradle.api.Project
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junit.JUnitOptions
import org.gradle.api.tasks.testing.testng.TestNGOptions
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
        task.useGradleTest.set(project.provider {
            val test = testTask.get()
            val knownActions = 1 + (if (project.providers.gradleProperty("mutakt").orNull == "true") 1 else 0) +
                (if (project.plugins.hasPlugin("jacoco")) 1 else 0)
            val selectors = when (val options = test.options) {
                is JUnitOptions -> if (options.includeCategories.isNotEmpty() || options.excludeCategories.isNotEmpty())
                    "JUnit 4 categories" else null
                is TestNGOptions -> if (options.includeGroups.isNotEmpty() || options.excludeGroups.isNotEmpty())
                    "TestNG groups" else null
                else -> null
            }
            when (val mode = extension.testExecution.get()) {
                "gradle" -> true
                "junit" -> {
                    if (selectors != null) throw GradleException(
                        "mutakt: direct JUnit execution cannot apply $selectors configured on ${test.path}; " +
                            "use testExecution.set(\"auto\") or testExecution.set(\"gradle\")",
                    )
                    false
                }
                "auto" -> selectors != null || preferGradle || test.forkEvery > 0 || test.maxParallelForks > 1 ||
                    test.actions.size > knownActions || test.filter.includePatterns.isNotEmpty() ||
                    test.filter.excludePatterns.isNotEmpty()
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
            entries("excludedTask", prepared.filter { it.project.rootDir == project.rootDir }.map { it.path }.sorted())
            settings
        })
        task.gradleBuildFiles.from(project.fileTree(project.rootDir) { tree ->
            tree.include("**/*.gradle", "**/*.gradle.kts", "**/gradle.properties", "gradle/*.toml")
            tree.exclude("**/build/**", "**/.gradle/**", "**/.git/**")
        })
    }
}
