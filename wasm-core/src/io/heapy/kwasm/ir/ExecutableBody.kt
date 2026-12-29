package io.heapy.kwasm.ir

import io.heapy.kwasm.binary.AtomicOrder
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import kotlin.jvm.JvmInline

/**
 * One immutable word per source instruction. The array index is the guest PC, including
 * at runtime exits. Wide literals, GC descriptors and structured control payloads borrow
 * the frozen source at that PC. No entry contains an instance or a host address.
 */
@JvmInline
internal value class ExecutableBody private constructor(private val words: LongArray) {
    constructor(source: FrozenInstructions) : this(LongArray(source.size) { lower(source[it]).bits })
    val size: Int get() = words.size
    operator fun get(pc: Int): IrInstruction = IrInstruction(words[pc])
}

/** Uncached bodies use the identical lowering rules without allocating a code array. */
internal fun ExecutableBody?.operation(source: List<Instr>, pc: Int): IrInstruction =
    if (this == null) lower(source[pc]) else this[pc]

private const val RUNTIME = 1 shl 16
private const val CONTROL = 1 shl 17
private const val CALL = 1 shl 18
private const val TRAP = 1 shl 19
private const val INDEX_SHIFT = 20

/**
 * The low half holds a 16-bit operation, effects and a 12-bit memory or table index.
 * The high half is a signed literal, raw float bits, an index or an unsigned offset.
 * A runtime exit always precedes the source instruction, including its fuel charge.
 */
@JvmInline
internal value class IrInstruction(val bits: Long) {
    val opcode: Int get() = bits.toInt() and 0xFFFF
    val primaryOpcode: Int get() = bits.toInt() and 0xFF
    val subOpcode: Int get() = if (primaryOpcode == 0xFD) immediate else opcode ushr 8
    val atomicOrder: AtomicOrder?
        get() = if (primaryOpcode == 0xfe && subOpcode != 4) AtomicOrder.entries[immediate] else null
    val needsRuntime: Boolean get() = bits.toInt() and RUNTIME != 0
    val changesControl: Boolean get() = bits.toInt() and CONTROL != 0
    val callCheckpoint: Boolean get() = bits.toInt() and CALL != 0
    val mayTrap: Boolean get() = bits.toInt() and TRAP != 0
    val numeric: Instr.Numeric? get() = if (needsRuntime) null else numericOperator(opcode)
    /** A nontrapping instruction can still read or mutate guest state. */
    val pureI32Arity: Int get() = if (mayTrap) 0 else numeric?.i32Arity ?: 0
    val immediate: Int get() = (bits shr 32).toInt()
    val memoryIndex: Int get() = bits.toInt() ushr INDEX_SHIFT
    val tableIndex: Int get() = bits.toInt() ushr INDEX_SHIFT
    val offset: ULong get() = (bits ushr 32).toULong()

    companion object {
        /** Stops lookahead at the end of a block or at an unencodable operand. */
        val Exit = IrInstruction((RUNTIME or TRAP).toLong())
    }
}

/** The same tag identifies a scalar in a stack slot and in a register recovery map. */
internal object Scalar {
    const val NONE: Byte = 0
    const val I32: Byte = 1
    const val I64: Byte = 2
    const val F32: Byte = 3
    const val F64: Byte = 4
    const val V128: Byte = 7
}

internal val ValType.scalarTag: Byte get() = when (this) {
    ValType.I32 -> Scalar.I32
    ValType.I64 -> Scalar.I64
    ValType.F32 -> Scalar.F32
    ValType.F64 -> Scalar.F64
    else -> Scalar.NONE
}

/** Vectors have a single logical tag but never fit a scalar literal or template. */
internal val ValType.registerTag: Byte get() = if (this === ValType.V128) Scalar.V128 else scalarTag

private val scalarEffects = IntArray(256) { opcode ->
    when (opcode) {
        in 0x02..0x04, 0x06, in 0x0C..0x0F, 0x1F -> CONTROL
        0x00 -> TRAP
        0x01 -> 0
        0xD5, 0xD6 -> CONTROL
        in 0x08..0x0A -> CONTROL or TRAP
        in 0x10..0x15 -> CONTROL or CALL or TRAP
        in 0xE2..0xE6 -> RUNTIME or CALL or TRAP
        in 0x1A..0x1C, in 0x20..0x24, in 0x41..0x44, in 0xD0..0xD3, 0xFC -> 0
        in 0x25..0x26, in 0x28..0x40, 0xD4 -> TRAP
        in 0x45..0xC4 -> if (numericOperator(opcode)!!.mayTrap) TRAP else 0
        else -> RUNTIME or TRAP
    }
}

private fun effects(opcode: Int): Int = when {
    opcode in 0..255 -> scalarEffects[opcode]
    opcode in 0x01FC..0x07FC && opcode and 255 == 0xFC -> 0
    opcode in 0x80FC..0xbbFC && opcode and 255 == 0xFC -> 0
    else -> RUNTIME or TRAP
}

private fun Instr.loweredEffects(): Int = when {
    this is Instr.ArrayAccess -> RUNTIME or TRAP
    this is Instr.Bulk -> TRAP
    this is Instr.WideArithmetic -> 0
    this === Instr.RefI31 -> 0
    this is Instr.Gc || this is Instr.RefCast || this is Instr.RefGetDesc -> TRAP
    this is Instr.RefTest -> 0
    this is Instr.BrOnCast -> if (descriptor) CONTROL or TRAP else CONTROL
    else -> effects(opcode)
}

internal fun lower(instruction: Instr): IrInstruction {
    // A relaxed subopcode would overlap RUNTIME in the low word. Keep the
    // full index in the high word and fetch typed immediates at the source PC.
    if (instruction is Instr.Simd) {
        val descriptor = if (instruction.operation.mayTrap) 0xfd or TRAP else 0xfd
        return IrInstruction((instruction.operation.subOpcode.toLong() shl 32) or descriptor.toLong())
    }
    if (instruction is Instr.Atomic) {
        val descriptor = instruction.opcode or RUNTIME or (if (instruction.operation.hasMemory) TRAP else 0)
        return IrInstruction((instruction.order.ordinal.toLong() shl 32) or descriptor.toLong())
    }
    val opcode = instruction.opcode
    val effects = instruction.loweredEffects()
    if (effects and RUNTIME != 0) return IrInstruction(effects.toLong())
    val immediate = when (instruction) {
        is Instr.Indexed -> instruction.index
        // Reads and writes use the runtime layout. Only allocation needs the declared type.
        is Instr.GcInitializer -> instruction.typeIndex
        is Instr.ArrayNewData -> instruction.typeIndex
        is Instr.ArrayNewElem -> instruction.typeIndex
        is Instr.StructGet -> instruction.fieldIndex
        is Instr.StructSet -> instruction.fieldIndex
        is Instr.ArrayInitData -> instruction.dataSegment
        is Instr.ArrayInitElem -> instruction.elementSegment
        is Instr.I32Const -> instruction.value
        is Instr.F32Const -> instruction.value.toRawBits()
        is Instr.Throw -> instruction.tagIndex
        is Instr.Rethrow -> instruction.depth
        is Instr.Call -> instruction.funcIndex
        is Instr.CallRef -> instruction.typeIndex
        is Instr.CallIndirect -> {
            if (instruction.tableIndex !in 0..0xFFF) return IrInstruction((effects or RUNTIME).toLong())
            val descriptor = opcode or effects or (instruction.tableIndex shl INDEX_SHIFT)
            return IrInstruction((instruction.typeIndex.toLong() shl 32) or descriptor.toUInt().toLong())
        }
        is Instr.BrOnCast -> instruction.depth
        is Instr.BrOnNull -> instruction.depth
        is Instr.BrOnNonNull -> instruction.depth
        is Instr.Br -> instruction.depth
        is Instr.BrIf -> instruction.depth
        is Instr.Drop -> instruction.n
        is Instr.RefFunc -> instruction.funcIndex
        is Instr.MemorySize -> instruction.memoryIndex
        is Instr.MemoryGrow -> instruction.memoryIndex
        is Instr.Load -> return memoryWord(opcode, instruction.memoryIndex, instruction.offset)
        is Instr.Store -> return memoryWord(opcode, instruction.memoryIndex, instruction.offset)
        else -> 0
    }
    return IrInstruction((immediate.toLong() shl 32) or (opcode or effects).toLong())
}

private fun memoryWord(opcode: Int, memory: Int, offset: ULong): IrInstruction {
    if (memory !in 0..0xFFF || offset > UInt.MAX_VALUE.toULong()) {
        return IrInstruction.Exit
    }
    val descriptor = opcode or TRAP or (memory shl INDEX_SHIFT)
    return IrInstruction((offset.toLong() shl 32) or descriptor.toUInt().toLong())
}
