package dev.mutakt.compiler

import org.jetbrains.kotlin.ir.symbols.IrValueSymbol

/** Possible results of comparing two stable primitive values. IEEE comparisons also allow unordered. */
internal object OrderMask {
    const val LESS = 1
    const val EQUAL = 2
    const val GREATER = 4
    const val UNORDERED = 8
    const val ORDERED = LESS or EQUAL or GREATER
    const val ALL = ORDERED or UNORDERED

    fun of(sign: Int): Int = when {
        sign < 0 -> LESS
        sign > 0 -> GREATER
        else -> EQUAL
    }

    fun reversed(mask: Int): Int {
        var result = mask and (EQUAL or UNORDERED)
        if (mask and LESS != 0) result = result or GREATER
        if (mask and GREATER != 0) result = result or LESS
        return result
    }

    /** Given the outcomes for a:b and b:c, which outcomes for a:c are possible? */
    fun compose(first: Int, second: Int): Int {
        if (first == 0 || second == 0) return 0
        // If b can be NaN on both edges, they tell us nothing about a and c.
        if (first and second and UNORDERED != 0) return ALL
        var result = (first or second) and UNORDERED
        if (first and EQUAL != 0) result = result or second
        if (second and EQUAL != 0) result = result or first
        if (first and LESS != 0 && second and GREATER != 0 ||
            first and GREATER != 0 && second and LESS != 0) return result or ORDERED
        return result or (first and second and (LESS or GREATER))
    }
}

/** Store only comparisons encountered on the path. Infer transitive constraints on demand. */
internal class ValueRelations private constructor(private val edges: Map<IrValueSymbol, Map<IrValueSymbol, Int>>) {
    companion object {
        val EMPTY = ValueRelations(emptyMap())
    }

    fun with(left: IrValueSymbol, right: IrValueSymbol, mask: Int): ValueRelations {
        val forward = edges[left].orEmpty() + (right to mask)
        val backward = edges[right].orEmpty() + (left to OrderMask.reversed(mask))
        return ValueRelations(edges + mapOf(left to forward, right to backward))
    }

    fun from(start: IrValueSymbol, universe: Int): Map<IrValueSymbol, Int> {
        val neighbors = edges[start] ?: return emptyMap()
        val possible = neighbors.toMutableMap()
        val pending = ArrayDeque(neighbors.keys)
        while (pending.isNotEmpty()) {
            val via = pending.removeFirst()
            val toVia = possible.getValue(via)
            for ((end, edge) in edges.getValue(via)) {
                if (end == start) continue
                val previous = possible[end] ?: universe
                val narrowed = previous and OrderMask.compose(toVia, edge)
                if (narrowed != previous) {
                    possible[end] = narrowed
                    pending.addLast(end)
                }
            }
        }
        return possible
    }

    /** Only the relations between values in [keep]. What passed through another value is not kept. */
    fun restrictedTo(keep: Set<IrValueSymbol>): ValueRelations {
        val kept = edges.filterKeys { it in keep }.mapValues { (_, outgoing) -> outgoing.filterKeys { it in keep } }.filterValues { it.isNotEmpty() }
        return if (kept.isEmpty()) EMPTY else ValueRelations(kept)
    }

    /** The orders both sets allow between each pair. Null when some pair has none left. */
    fun meet(other: ValueRelations): ValueRelations? {
        if (this === other || other === EMPTY) return this
        if (this === EMPTY) return other
        val merged = edges.mapValues { (_, outgoing) -> outgoing.toMutableMap() }.toMutableMap()
        for ((start, outgoing) in other.edges) {
            val into = merged.getOrPut(start) { mutableMapOf() }
            for ((end, mask) in outgoing) {
                val both = (into[end] ?: mask) and mask
                if (both == 0) return null
                into[end] = both
            }
        }
        return ValueRelations(merged)
    }

    fun join(other: ValueRelations, universe: (IrValueSymbol) -> Int): ValueRelations {
        if (this === other) return this
        if (this === EMPTY || other === EMPTY) return EMPTY
        val common = buildMap {
            for ((start, mine) in edges) {
                val theirs = other.edges[start] ?: continue
                val outgoing = buildMap {
                    for ((end, mask) in mine) {
                        val alternative = theirs[end] ?: continue
                        val union = mask or alternative
                        if (union != universe(start)) put(end, union)
                    }
                }
                if (outgoing.isNotEmpty()) put(start, outgoing)
            }
        }
        return if (common.isEmpty()) EMPTY else ValueRelations(common)
    }
}
