package dev.mutakt.compiler

import org.jetbrains.kotlin.fir.contracts.description.ConeContractConstantValues
import org.jetbrains.kotlin.fir.contracts.description.ConeEffectDeclaration
import org.jetbrains.kotlin.fir.contracts.description.ConeReturnsEffectDeclaration
import org.jetbrains.kotlin.fir.types.ConeClassLikeType
import org.jetbrains.kotlin.fir.types.ConeDefinitelyNotNullType
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.ir.symbols.IrClassSymbol
import org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.makeNullable
import org.jetbrains.kotlin.ir.types.starProjectedType
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.Name

/** Branches on which the observed result proves a conditional effect. */
internal enum class ContractOutcome(val onTrue: Boolean, val onFalse: Boolean) {
    YES(true, false), NO(false, true), BOTH(true, true),
}

/** The test is either the Boolean result itself or its equality to null. A contract
 * that says nothing about this observation must not introduce a type fact. */
internal fun contractOutcome(effect: ConeEffectDeclaration, testNull: Boolean, nullable: Boolean): ContractOutcome? =
    when ((effect as? ConeReturnsEffectDeclaration)?.value) {
        ConeContractConstantValues.TRUE -> if (testNull) null else ContractOutcome.YES
        ConeContractConstantValues.FALSE -> if (testNull) null else ContractOutcome.NO
        ConeContractConstantValues.WILDCARD -> ContractOutcome.BOTH
        ConeContractConstantValues.NULL -> if (testNull) ContractOutcome.YES else null
        ConeContractConstantValues.NOT_NULL -> when {
            testNull -> ContractOutcome.NO
            !nullable -> ContractOutcome.BOTH
            else -> null
        }
        else -> null
    }

/** Substitute the actual type argument before applying the contract's nullability.
 * For instance, T & Any at a call with T = String? proves String. */
@OptIn(UnsafeDuringIrConstructionAPI::class)
internal fun resolveContractType(
    type: ConeKotlinType,
    findClass: (ClassId) -> IrClassSymbol?,
    typeArgument: (Name) -> IrType?,
): IrType? {
    val declared = if (type is ConeDefinitelyNotNullType) type.original else type
    val resolved = when (declared) {
        is ConeClassLikeType -> findClass(declared.lookupTag.classId)?.starProjectedType
        is ConeTypeParameterType -> typeArgument(declared.lookupTag.name)
        else -> null
    } ?: return null
    return when {
        type is ConeDefinitelyNotNullType -> resolved.makeNotNull()
        type.isMarkedNullable -> resolved.makeNullable()
        else -> resolved
    }
}
