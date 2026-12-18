package dev.mutakt.compiler

import org.jetbrains.kotlin.fir.contracts.description.ConeConstantReference
import org.jetbrains.kotlin.fir.contracts.description.ConeContractConstantValues
import org.jetbrains.kotlin.fir.types.ConeFlexibleType
import org.jetbrains.kotlin.fir.types.constructClassLikeType
import org.jetbrains.kotlin.name.StandardClassIds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SmartCastContractsTest {
    @Test
    fun effectsRequireEvidenceFromTheObservedReturnValue() {
        fun checkOutcomes(
            value: ConeConstantReference,
            bool: ContractOutcome?,
            nullableBool: ContractOutcome?,
            nullCheck: ContractOutcome?,
        ) {
            assertEquals(bool, contractOutcome(value, testNull = false, nullable = false))
            assertEquals(nullableBool, contractOutcome(value, testNull = false, nullable = true))
            assertEquals(nullCheck, contractOutcome(value, testNull = true, nullable = true))
        }
        with(ConeContractConstantValues) {
            checkOutcomes(TRUE, ContractOutcome.YES, ContractOutcome.YES, null)
            checkOutcomes(FALSE, ContractOutcome.NO, ContractOutcome.NO, null)
            checkOutcomes(WILDCARD, ContractOutcome.BOTH, ContractOutcome.BOTH, ContractOutcome.BOTH)
            checkOutcomes(NULL, null, null, ContractOutcome.YES)
            checkOutcomes(NOT_NULL, ContractOutcome.BOTH, null, ContractOutcome.NO)
        }
        checkOutcomes(ConeConstantReference("unknown"), null, null, null)
    }

    @Test
    fun unresolvedAndFlexibleContractTypesDoNotEstablishAClass() {
        val string = StandardClassIds.String.constructClassLikeType(emptyArray(), false)
        val nullable = StandardClassIds.String.constructClassLikeType(emptyArray(), true)
        val platform = ConeFlexibleType(string, nullable, true)
        val lookedUp = mutableListOf<String>()
        for (type in listOf(string, platform)) {
            val resolved = resolveContractType(type, { lookedUp += it.asFqNameString(); null }) {
                error("A class is not a type parameter")
            }
            assertNull(resolved)
        }
        assertEquals(listOf("kotlin.String"), lookedUp)
    }
}
