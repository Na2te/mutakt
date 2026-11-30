package dev.mutakt.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinJvmFactory
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import java.io.File

private class CompilationCopy(
    val original: KotlinJvmCompile,
    val jar: TaskProvider<Jar>?,
    val task: TaskProvider<out KotlinJvmCompile>,
)

private const val COPY_LOCATIONS = "dev.mutakt.testCompilationCopyLocations"
private typealias CopyLocations = Map<File, Provider<Directory>>

private fun copyLocations(copies: List<CompilationCopy>): CopyLocations {
    val locations = mutableMapOf<File, Provider<Directory>>()
    for (copy in copies) {
        val output = copy.task.flatMap { it.destinationDirectory }
        locations[copy.original.destinationDirectory.get().asFile] = output
        copy.jar?.get()?.archiveFile?.get()?.asFile?.let { locations[it] = output }
    }
    return locations
}

// Projects may load mutakt in different plugin classloaders. Share Gradle providers and file paths across that boundary.
@Suppress("UNCHECKED_CAST")
private fun Project.testCopyLocations(): Provider<CopyLocations>? {
    val extra = extensions.extraProperties
    return if (extra.has(COPY_LOCATIONS)) extra.get(COPY_LOCATIONS) as Provider<CopyLocations> else null
}

/** Kotlin consumers can inline main code into test classes or fixtures. Compile a test-only copy of each one actually on the classpath. */
internal fun configureTestCompilationCopies(
    project: Project,
    kotlin: KotlinJvmExtension,
    mutants: KotlinCompilation<*>,
    runtime: FileCollection,
    source: KotlinCompilation<*>?,
) {
    val defaultCompilations = setOf("main", "test", "mutakt")
    val extra = kotlin.target.compilations.filter { it.name !in defaultCompilations }
    val upstream = source?.target?.project?.testCopyLocations()
    if (extra.isEmpty() && upstream == null) return
    val ownClasses = mutants.output.classesDirs
    val mutationClasses = source?.output?.classesDirs?.plus(ownClasses) ?: ownClasses
    // The public task factory's plugin lives in the applied Kotlin/JVM plugin. Keep our Gradle plugin API-only at load time.
    val factory by lazy {
        val loader = project.plugins.getPlugin("org.jetbrains.kotlin.jvm").javaClass.classLoader
        val api = loader.loadClass("org.jetbrains.kotlin.gradle.plugin.KotlinApiPlugin").asSubclass(Plugin::class.java)
        project.plugins.apply(api) as KotlinJvmFactory
    }
    val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
    val copies = extra.map { compilation ->
        val original = compilation.compileTaskProvider.get() as KotlinJvmCompile
        val taskName = "compileMutakt${compilation.name.replaceFirstChar(Char::uppercaseChar)}ConsumersKotlin"
        val task = factory.registerKotlinJvmCompileTask(taskName, original.compilerOptions, project.provider { kotlin.explicitApi })
        task.configure { copy ->
            copy.dependsOn(original)
            copy.setSource(original.sources)
            copy.source(original.javaClass.getMethod("getJavaSources").invoke(original) as FileCollection)
            copy.friendPaths.from(original.friendPaths, mutationClasses)
            copy.pluginClasspath.from(original.pluginClasspath)
            copy.pluginOptions.addAll(original.pluginOptions)
            copy.sourceSetName.set(original.sourceSetName)
            copy.useModuleDetection.set(original.useModuleDetection)
            copy.multiPlatformEnabled.set(original.multiPlatformEnabled)
            copy.destinationDirectory.set(project.layout.buildDirectory.dir("mutakt/consumers/${compilation.name}"))
        }
        val archive = sourceSets.findByName(compilation.name)?.jarTaskName?.takeIf { it in project.tasks.names }
            ?.let { project.tasks.named(it, Jar::class.java) }
        CompilationCopy(original, archive, task)
    }
    if (copies.isNotEmpty()) project.extensions.extraProperties.set(COPY_LOCATIONS, project.provider { copyLocations(copies) })

    // Insert the copy at the position of its original output. The original entry still supplies resources and Java classes.
    fun classpathWithCopies(original: FileCollection, local: List<CompilationCopy> = copies): FileCollection = project.files(project.provider {
        val locations = upstream?.get().orEmpty() + copyLocations(local)
        original.files.flatMap { entry -> listOfNotNull(locations[entry], entry) }
    }).builtBy(original)

    for (copy in copies) {
        copy.task.configure { task ->
            task.libraries.setFrom(mutationClasses, classpathWithCopies(copy.original.libraries, copies - copy), runtime)
        }
    }
    if (upstream != null) mutants.compileDependencyFiles = classpathWithCopies(mutants.compileDependencyFiles, emptyList())
    val tests = kotlin.target.compilations.getByName("test")
    tests.compileDependencyFiles = classpathWithCopies(tests.compileDependencyFiles)
    project.tasks.withType(Test::class.java).configureEach { test -> test.classpath = classpathWithCopies(test.classpath) }
}
