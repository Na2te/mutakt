package dev.mutakt.gradle

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.KotlinTopLevelExtensionConfig
import org.jetbrains.kotlin.gradle.plugin.CompilerPluginConfig
import org.jetbrains.kotlin.gradle.plugin.KotlinBasePlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinJvmFactory
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

internal val Project.isAndroidModule: Boolean
    get() = plugins.hasPlugin("com.android.application") || plugins.hasPlugin("com.android.library")

/** AGP가 만든 실제 로컬 Test 태스크를 사용하되 APK/AAR용 컴파일 결과에는 변이를 넣지 않음. */
internal fun configureAndroidMutation(
    project: Project,
    register: (String, TaskProvider<Test>, String) -> Unit,
) {
    for (plugin in listOf("com.android.application", "com.android.library")) project.pluginManager.withPlugin(plugin) {
        project.afterEvaluate { registerAndroidVariants(project, register) }
    }
}

private fun registerAndroidVariants(project: Project, register: (String, TaskProvider<Test>, String) -> Unit) {
    val tests = project.tasks.withType(Test::class.java).filter {
        it.name.startsWith("test") && it.name.endsWith("UnitTest")
    }
    val aggregate = project.tasks.register("mutate") { task ->
        task.group = "verification"
        task.description = "Runs mutation tests for all Android variants with local unit tests"
    }
    val factory = project.plugins.filterIsInstance<KotlinJvmFactory>().singleOrNull()
    if (project.mutantsEnabled && factory == null) {
        throw GradleException("mutakt Android support requires AGP 9 with built-in Kotlin enabled")
    }
    val compilerArtifact = if (project.mutantsEnabled) compilerArtifactFor((factory as KotlinBasePlugin).pluginVersion) else null
    for (test in tests) {
        val suffix = test.name.removePrefix("test").removeSuffix("UnitTest")
        val variant = suffix.replaceFirstChar(Char::lowercaseChar)
        if (compilerArtifact != null) createAndroidMutants(project, factory!!, test, suffix, variant, compilerArtifact)
        val name = "mutate$suffix"
        register(name, project.tasks.named(test.name, Test::class.java), variant)
        aggregate.configure { it.dependsOn(name) }
    }
    if (tests.isEmpty()) aggregate.configure { task ->
        task.doFirst { throw GradleException("mutakt: no Android local unit-test variants are enabled in this module") }
    }
}

private fun createAndroidMutants(
    project: Project, factory: KotlinJvmFactory, test: Test, suffix: String, variant: String, compilerArtifact: String,
) {
    val original = project.tasks.named("compile${suffix}Kotlin", KotlinJvmCompile::class.java)
    val runtime = project.configurations.maybeCreate("mutaktAndroidRuntime").apply {
        isCanBeConsumed = false
        resolutionStrategy.deactivateDependencyLocking()
    }
    if (runtime.dependencies.isEmpty()) project.dependencies.add(runtime.name, "$GROUP:mutakt-runtime:$VERSION")
    val compiler = project.configurations.maybeCreate("mutaktAndroidCompiler").apply {
        isCanBeConsumed = false
        resolutionStrategy.deactivateDependencyLocking()
    }
    if (compiler.dependencies.isEmpty()) project.dependencies.add(compiler.name, "$GROUP:$compilerArtifact:$VERSION")
    val catalogDir = project.layout.buildDirectory.dir("mutakt/$variant/catalog")
    val catalog = catalogDir.map { it.file("mutants.tsv") }
    val kotlin = project.extensions.getByName("kotlin") as KotlinTopLevelExtensionConfig
    // The factory creates separate options with conventions from the original; changing them cannot mutate the APK compilation.
    val mutants = factory.registerKotlinJvmCompileTask("compileMutakt${suffix}Kotlin", original.get().compilerOptions,
        project.provider { kotlin.explicitApi })
    mutants.configure { task ->
        task.dependsOn(original)
        task.setSource(original.map { it.sources })
        // KotlinCompile splits Java inputs from `sources`. They are needed to resolve mixed Kotlin/Java modules.
        task.source(original.map { it.javaClass.getMethod("getJavaSources").invoke(it) as FileCollection })
        task.libraries.from(original.map { it.libraries }, runtime)
        task.friendPaths.from(original.map { it.friendPaths })
        task.pluginClasspath.from(original.map { it.pluginClasspath }, compiler)
        task.pluginOptions.addAll(original.flatMap { it.pluginOptions })
        task.sourceSetName.set(variant)
        task.useModuleDetection.set(true)
        task.multiPlatformEnabled.set(false)
        task.destinationDirectory.set(project.layout.buildDirectory.dir("mutakt/$variant/classes"))
        task.outputs.dir(catalogDir).withPropertyName("mutaktCatalog")
        task.javaClass.getMethod("setIncremental", Boolean::class.javaPrimitiveType).invoke(task, false)
        task.compilerOptions.freeCompilerArgs.addAll(PLUGINS_AFTER_MUTAKT.map { "-Xcompiler-plugin-order=dev.mutakt>$it" })
        task.compilerOptions.freeCompilerArgs.add("-Xcompiler-plugin-order=org.jetbrains.kotlin.powerassert>dev.mutakt")
        task.pluginOptions.add(project.provider {
            CompilerPluginConfig().apply {
                listOf(
                    "enabled" to "true",
                    "catalog" to catalog.get().asFile.path,
                    "module" to project.mutationModuleId(variant),
                    "exclude" to project.layout.buildDirectory.get().asFile.path,
                    "original-classes" to original.get().destinationDirectory.get().asFile.path,
                ).forEach { (key, value) -> addPluginArgument("dev.mutakt", SubpluginOption(key, encodeOptionValue(value))) }
            }
        })
    }
    val classes = project.files(mutants.flatMap { it.destinationDirectory })
    test.classpath = classes + test.classpath + runtime
    project.tasks.named("compile${suffix}UnitTestKotlin", KotlinJvmCompile::class.java).configure { task ->
        // Inline functions must be read from mutant bytecode at test compilation time.
        val originalLibraries = project.files(task.libraries.from.toList())
        task.libraries.setFrom(classes, originalLibraries, runtime)
        task.friendPaths.from(classes)
    }
    project.tasks.named("compile${suffix}UnitTestJavaWithJavac", JavaCompile::class.java).configure { task ->
        task.classpath = classes + task.classpath + runtime
    }
}
