package dev.mutakt.testing

import dev.mutakt.runtime.MutantSwitch
import java.io.Closeable
import java.net.URLClassLoader

/** A fixture can select its own mutants without changing the mutant testing the fixture's caller. */
internal class IsolatedMutantRuntime(parent: ClassLoader) : ClassLoader(parent), Closeable {
    private val runtime = URLClassLoader(
        arrayOf(MutantSwitch::class.java.protectionDomain.codeSource.location),
        ClassLoader.getPlatformClassLoader(),
    )
    private val switch = runtime.loadClass(MutantSwitch::class.java.name)
    private val read = switch.getMethod("getActiveMutant")
    private val select = switch.getMethod("setActiveMutant", String::class.java)

    var active: String
        get() = read.invoke(null) as String
        set(value) { select.invoke(null, value) }

    init { active = MutantSwitch.NO_MUTANT }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name.startsWith("dev.mutakt.runtime.")) runtime.loadClass(name) else super.loadClass(name, resolve)

    override fun close() = runtime.close()
}
