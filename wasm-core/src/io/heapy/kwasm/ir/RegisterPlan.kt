package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.FuncType
import kotlin.jvm.JvmInline

/**
 * A bounded plan for closed numeric functions and individual loops. Operands have fixed
 * slots relative to the frame, so a group of producers, an arithmetic operation
 * and a local assignment can run without intermediate stack traffic.
 *
 * Each group starts at a Wasm instruction boundary. [RegisterSite] maps it back
 * to the interpreter. Escape rows point back to the original group.
 * Table targets follow those rows in the same code buffer.
 */
internal class RegisterPlan(
    val code: IntArray,
    val sites: RegisterSites,
    val scopes: Array<ScalarScope>,
    val signature: FuncType,
    val locals: Int,
    val retained: RetainedLocals?,
    /** Registers per bank after coalescing, including any loop constants and global slots. */
    val stride: Int,
    /** Original operand high-water mark, including values never materialized by the VM. */
    val peak: Int,
    val frameCost: Int,
    val usesMemory: Boolean,
    val recursive: Boolean,
    /** Mixed programs keep the upper halves of their registers in a second bank. */
    val mixed: Boolean,
    /** Vector plans use two more banks for bits 64..127 of every register. */
    val vectors: Boolean,
    val canonicalizeNaNs: Boolean,
    /** Acyclic functions without memory accesses or global writes can retry from entry. */
    val directCall: Boolean,
    /** Static counts in this plan. No counters are updated during guest execution. */
    val accumulatorTransfers: Int,
    val superinstructions: Int,
    /** Tail words identify instance globals. Complemented indices are written back on exit. */
    val globalCount: Int,
    val kernels: Array<VectorBinding>?,
) {
    val globalBase: Int get() = stride - globalCount
    fun global(position: Int): RegisterGlobal = RegisterGlobal(code[code.size - globalCount + position])

    val parameters: Int = signature.params.size
    val frameWords: Int get() = stride * (if (vectors) 4 else if (mixed) 2 else 1)
    fun mapBytes(height: Int): Int = if (mixed) 2 * height else height

    /** The default operand register is its position above the locals. */
    fun operand(site: RegisterSite, index: Int): Int {
        if (site.recovery < 0) return locals + index
        return recoveryByte(site, index)
    }

    fun operandTag(site: RegisterSite, index: Int): Byte =
        if (mixed) recoveryByte(site, site.height + index).toByte() else Scalar.I32

    private fun recoveryByte(site: RegisterSite, index: Int): Int {
        val word = code[site.recovery + index / 4]
        return (word ushr ((index % 4) * 8)) and 255
    }
}

/** Keep the hot checkpoint cost in the low bits. Scope references stay in a parallel array. */
@JvmInline
internal value class RegisterSites(private val words: LongArray) {
    val size: Int get() = words.size
    val indices: IntRange get() = words.indices
    operator fun get(row: Int): RegisterSite = RegisterSite(words[row])
    operator fun set(row: Int, site: RegisterSite) { words[row] = site.bits }
}

/**
 * One primitive word per row. PCs and costs include 1024, height includes 128.
 * The upper 23 bits are the one-based word index of the operand map in the code.
 */
@JvmInline
internal value class RegisterSite(val bits: Long) {
    val after: Int get() = bits.toInt() and 0x7ff
    /** Fallthrough cost up to the resume PC, including a fused call's argument. */
    val offset: Int get() = (bits.toInt() ushr 11) and 0x7ff
    val height: Int get() = (bits.toInt() ushr 22) and 255
    val pc: Int get() = (bits ushr 30).toInt() and 0x7ff
    val recovery: Int get() = (bits ushr 41).toInt() - 1

    constructor(pc: Int, height: Int, offset: Int, recovery: Int, after: Int) : this(
        after.toLong() or (offset.toLong() shl 11) or (height.toLong() shl 22) or
            (pc.toLong() shl 30) or ((recovery + 1).toLong() shl 41),
    ) {
        check(pc in 0..0x7ff && height in 0..255 && offset in 0..after && after <= 0x7ff &&
            recovery in -1 until 0x7fffff)
    }
}

/** One branch-table choice, including the default. Offsets and rows fit the bounded plan. */
@JvmInline
internal value class RegisterTarget(val bits: Int) {
    val row: Int get() = bits and 0xffff
    val adjustment: Int get() = bits shr 16

    constructor(row: Int, adjustment: Int) : this((adjustment shl 16) or row) {
        check(row in 0..0xffff && adjustment in Short.MIN_VALUE..Short.MAX_VALUE)
    }
}

/** One metadata word per distinct global. Values belong to the instance running the program. */
@JvmInline
internal value class RegisterGlobal(val bits: Int) {
    val written: Boolean get() = bits < 0
    val index: Int get() = if (written) bits.inv() else bits

    constructor(index: Int, written: Boolean) : this(if (written) index.inv() else index)
}

/**
 * Fixed-width rows contain an opcode byte, two flags, a signed 22-bit payload and two inputs.
 * The payload is a destination register, a TABLE default index, a return cost or a branch adjustment.
 *
 * The low byte of a register input identifies its slot. Higher bytes can hold a second
 * register and an inner arithmetic opcode, an extraction shift, or a branch target.
 * For a plain branch they hold the optional [ScalarTransfer] and the last input is the target.
 * A TABLE indexes [RegisterTarget] words followed by optional transfers in the same code buffer.
 * ROTATE_PAIR packs two inputs and an outer opcode, then two five-bit left distances.
 * CHAIN_WIDE uses register operands throughout. Its last word is zero for a pair.
 * A third operation uses that word for a register byte, a 16-bit opcode and its operand order.
 * PAIR_LOAD reads an i32 pointer, then performs the encoded load using that pointer.
 * Its two unsigned 16-bit offsets share the last word, first load in the high half.
 * A numeric load pair stores the other register above the load width and the
 * arithmetic opcode above the result byte. A literal replaces a zero displacement.
 * LOAD_TREE joins a zero-offset load and a separate wide chain. The header has
 * the load opcode minus 0x28 in bits 18..21, two reversal flags and the load's
 * arithmetic opcode in the top byte. Input A packs address:8, load peer:8,
 * x:7, y:7 and log2(width):2. B holds the remaining slot:7, a bit selecting
 * which operation consumes the loaded result, then three chain opcode bytes.
 * COPY_BACK packs source and destination in the last word. As with STEP the
 * local update precedes the poll, so the exit site belongs to the branch.
 * ACC_I32 and ACC_WIDE store the original numeric opcode above the left input.
 * SIMD packs up to three 8-bit inputs in A. B is a subopcode or a memory displacement.
 * The source PC identifies immutable literals, shuffle masks and lane immediates.
 * LOAD_VECTOR keeps the load address below up to two vector inputs in A. The final
 * input comes from memory at displacement B. The payload holds destination and subopcode.
 * VECTOR_KERNEL indexes a store-local binding. A is the base local and B the maximum displacement.
 * RETURN packs its arithmetic opcode above the input and an optional taken-edge result above it.
 * END's first input is zero on completion or the one-based index of an escaping branch.
 */
internal object RegisterOp {
    const val STEP = 16
    const val ROTATE_PAIR = 19
    const val PAIR_I32 = 21
    const val CHAIN_WIDE = 22
    const val PAIR_LOAD = 23
    const val LOAD_I32 = 24
    const val LOAD_WIDE = 25
    const val COPY_BACK = 26
    const val LOAD_TREE = 27
    const val ACC_I32 = 28
    const val ACC_WIDE = 29
    const val V128_LOAD = 32
    const val V128_STORE = 33
    const val LOAD_VECTOR = 34
    // 0x23 and 0x24 are global accesses until the final slot allocation.
    const val VECTOR_KERNEL = 0x25
    const val REVERSE = 0x100 // on pairs, the inner result is the right input
    const val REVERSE_LAST = 1 shl 24 // in the optional final word of CHAIN_WIDE
    const val TREE_REVERSE_SECOND = 1 shl 22
    const val TREE_REVERSE_THIRD = 1 shl 23
    const val TREE_LOAD_LAST = 1 shl 7 // in the last word of LOAD_TREE
    const val ACC = MAX_REGISTERS
    const val LITERAL = 255 // one full-width literal or two signed half words in the final word
    const val WHEN_NONZERO = 0x100 // on STEP and COPY_BACK
    const val WHEN_ZERO = 0x200
    const val PAYLOAD_SHIFT = 10
    const val WIDTH = 3
}
