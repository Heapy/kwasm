package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr

/**
 * A bounded plan for closed i32 functions and individual loops. Operands have fixed
 * slots relative to the frame, so a group of producers, an arithmetic operation
 * and a local assignment can run without intermediate stack traffic.
 *
 * Each group starts at a Wasm instruction boundary. [I32Site] maps it back
 * to the interpreter. Trailing exit rows point back to the original group.
 */
internal class I32Plan(
    val code: IntArray,
    val sites: Array<I32Site>,
    val parameters: Int,
    val locals: Int,
    val stride: Int,
    val frameCost: Int,
    val usesMemory: Boolean,
    val recursive: Boolean,
    val tables: Array<IntArray>,
) {
    val codeWords: Int = code.size + tables.sumOf { it.size }
    val readOnlyFunction: Boolean = usesMemory && !recursive &&
        sites.last().scope.kind == ControlKind.Function &&
        (code.indices step I32Op.WIDTH).none { code[it] and 255 == I32Op.STORE }
}

internal class I32Scope(
    val body: List<Instr>,
    val parent: I32Scope?,
    val enteredAt: Int,
    val kind: ControlKind,
    val base: Int,
    val results: Int,
)

/** Offset is the fallthrough cost before any part of a fused row. */
internal class I32Site(val scope: I32Scope, val pc: Int, val height: Int, val offset: Int)

/**
 * The high bits hold a source count during planning. The final code uses
 * them for signed checkpoint adjustments on control transfers. Next are the
 * destination and two operands. A conditional binary row repurposes the
 * destination for its jump target. Other branches carry it in the last word.
 * A nonzero destination on IF_TRUE marks a tee condition in a local slot.
 * On END_LOOP it holds the one-based index of an escaping branch.
 * On RETURN it holds a fused binary opcode, or zero to return a slot.
 * A conditional RETURN also records the slot read by the taken branch.
 * A binary immediate normally has one input slot. For a pair its upper
 * bytes encode the inner slot and opcode. The last word is the constant.
 * EXTRACT packs a five-bit unsigned shift above the input slot and keeps
 * the full 32-bit mask in the last word.
 * Loads pack the address slot above their one-byte Wasm opcode. A call may
 * pack a nontrapping argument operation above its left operand slot.
 */
internal object I32Op {
    const val MOVE = 0
    const val CONST = 1
    const val CALL = 2
    const val RETURN = 3
    const val JUMP = 4
    const val IF_TRUE = 5
    const val IF_FALSE = 6
    const val LOAD = 7
    const val ENTER = 8
    const val STORE = 9
    const val SELECT = 10
    const val EQZ = 11
    const val TABLE = 12
    const val END_LOOP = 13
    const val EXTRACT = 14

    // Arithmetic rows retain their one-byte Wasm opcode.
    const val IMMEDIATE = 0x100
    const val BRANCH = 0x200
    const val COST_SHIFT = 10
    const val WIDTH = 4
}
