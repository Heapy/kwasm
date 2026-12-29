package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr.ArrayAccess
import io.heapy.kwasm.ir.scalarTag

internal fun executeArrayAccess(ins: ArrayAccess, stack: RuntimeValueStack) {
    val vector = ins.vector
    val vectorInput = vector != null && vector.inputs.isNotEmpty()
    val low = if (vectorInput) stack.vectorLow(stack.lastIndex) else 0L
    val high = if (vectorInput) stack.vectorHigh(stack.lastIndex) else 0L
    if (vectorInput) stack.dropLast(1)
    val value = if (vector == null && ins.store) stack.removeLastNumericBits() else 0L
    val address = stack.removeLastI32().toUInt().toLong() + ins.offset.toLong()
    val array = popArray(stack)
    val limit = array.size.toLong() * array.kind.width
    if (address + ins.bytes > limit) {
        throw ExecutionTrap(TrapKind.ARRAY_OUT_OF_BOUNDS, "byte address=$address, width=${ins.bytes}, size=$limit")
    }
    when {
        vector != null -> simdAccess(vector, ins.lane, low, high,
            read = { delta, width -> array.loadBits(address + delta, width) },
            write = { delta, width, bits -> array.storeBits(address + delta, width, bits) },
            result = { a, b -> stack.addLastV128(a, b) },
        )
        ins.store -> array.storeBits(address, ins.bytes, value)
        else -> {
            val bits = array.loadBits(address, ins.bytes)
            val extended = when (ins.opcode) {
                0x2c, 0x30 -> bits.toByte().toLong()
                0x2e, 0x32 -> bits.toShort().toLong()
                0x34 -> bits.toInt().toLong()
                else -> bits
            }
            stack.addLastNumericBits(checkNotNull(ins.scalar).type.scalarTag, extended)
        }
    }
}
