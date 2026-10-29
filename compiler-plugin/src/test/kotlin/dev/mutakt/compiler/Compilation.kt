package dev.mutakt.compiler

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files

/** Compiles [source] with the mutakt plugin loaded from the test classpath. */
fun compile(source: String): ClassLoader {
    val work = Files.createTempDirectory("mutakt").toFile()
    val src = File(work, "Source.kt").apply { writeText(source) }
    val out = File(work, "out")
    val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
    val pluginDirs = classpath.filter { "compiler-plugin" in it && "main" in it }

    val log = ByteArrayOutputStream()
    val exit = K2JVMCompiler().exec(
        PrintStream(log),
        src.path,
        "-d", out.path,
        "-no-stdlib", "-no-reflect",
        "-classpath", classpath.joinToString(File.pathSeparator),
        "-Xplugin=${pluginDirs.joinToString(",")}",
        "-P", "plugin:$PLUGIN_ID:enabled=true",
    )
    check(exit == ExitCode.OK) { "Compilation failed:\n$log" }
    return URLClassLoader(arrayOf(out.toURI().toURL()), Thread.currentThread().contextClassLoader)
}

/** Calls the top-level function [name] declared in `Source.kt`. */
fun ClassLoader.call(name: String, vararg args: Any?): Any? =
    loadClass("SourceKt").methods.single { it.name == name }.invoke(null, *args)
