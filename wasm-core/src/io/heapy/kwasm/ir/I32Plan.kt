package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Instr
import kotlin.jvm.JvmInline

/**
 * A bounded plan for closed i32 functions and individual loops. Operands have fixed
 * slots relative to the frame, so a group of producers, an arithmetic operation
 * and a local assignment can run without intermediate stack traffic.
 *
 * Each group starts at a Wasm instruction boundary. [I32Site] maps it back
 * to the interpreter. Escape rows point back to the original group.
 * Table targets follow those rows in the same code buffer.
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
) {
    /** A fused tee keeps the omitted br_if condition in its local until publication. */
    fun savedCondition(row: Int): Int {
        val pos = row * I32Op.WIDTH
        return if (code[pos] and 255 == I32Op.IF_TRUE && code[pos + 1] != 0) code[pos + 2] else -1
    }
}

internal class I32Scope(
    val body: List<Instr>,
    val parent: I32Scope?,
    val enteredAt: Int,
    val kind: ControlKind,
    val base: Int,
    val results: Int,
)

/** Fallthrough cost up to the exact resume PC, including a fused call's argument. */
internal class I32Site(val scope: I32Scope, val pc: Int, val height: Int, val offset: Int)

/** One branch-table choice, including the default. Offsets and rows fit the bounded plan. */
@JvmInline
internal value class I32Target(val bits: Int) {
    val row: Int get() = bits and 0xffff
    val adjustment: Int get() = bits shr 16

    constructor(row: Int, adjustment: Int) : this((adjustment shl 16) or row) {
        check(row in 0..0xffff && adjustment in Short.MIN_VALUE..Short.MAX_VALUE)
    }
}

/**
 * The high bits hold a source count during planning. The final code uses
 * them for signed checkpoint adjustments on control transfers. Next are the
 * destination and two operands. A conditional binary row repurposes the
 * destination for its jump target. Other branches carry it in the last word.
 * A nonzero destination on IF_TRUE marks a tee condition in a local slot.
 * TABLE holds the default index, selector slot and absolute offset of its [I32Target] words.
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
