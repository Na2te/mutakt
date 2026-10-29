@file:JvmName("MutantSwitch")

package dev.mutakt.runtime

/** System property that selects the mutant to activate when the JVM starts. */
public const val MUTANT_PROPERTY: String = "mutakt.mutant"

/** Value of [activeMutant] when no mutant is active. */
public const val NO_MUTANT: Int = -1

/**
 * Id of the mutant that is currently switched on.
 *
 * Instrumented code reads this at every mutation point, so a runner can switch
 * mutants between test runs without recompiling or restarting the JVM.
 */
@Volatile
public var activeMutant: Int = System.getProperty(MUTANT_PROPERTY)?.toIntOrNull() ?: NO_MUTANT

/** Called by instrumented code: `if (isMutantActive(id)) mutated else original`. */
public fun isMutantActive(id: Int): Boolean = activeMutant == id
