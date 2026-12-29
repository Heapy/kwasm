package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.lane
import io.heapy.kwasm.ir.packed
import io.heapy.kwasm.ir.replaceLane
import io.heapy.kwasm.ir.scalarTag
import io.heapy.kwasm.ir.signedLane
import io.heapy.kwasm.ir.simdHalf
import io.heapy.kwasm.ir.simdScalar

internal fun vector(low: Long, high: Long): Value.V128 {
    val bytes = ByteArray(16)
    for (i in 0..7) {
        bytes[i] = (low ushr (8 * i)).toByte()
        bytes[i + 8] = (high ushr (8 * i)).toByte()
    }
    return Value.V128(bytes)
}

internal fun Value.V128.word(offset: Int): Long {
    var word = 0L
    for (i in 0..7) word = word or ((bytes[offset + i].toLong() and 255) shl (8 * i))
    return word
}

internal fun execSimd(instance: Instance, ins: Simd, stack: RuntimeValueStack, canonicalize: Boolean) {
    when (ins) {
        is Simd.Constant -> stack.addLastV128(ins.low, ins.high)
        is Simd.Memory -> {
            val memory = instance.memories[ins.memoryIndex]
            val vector = ins.operation.inputs.isNotEmpty()
            val lo = if (vector) stack.vectorLow(stack.lastIndex) else 0L
            val hi = if (vector) stack.vectorHigh(stack.lastIndex) else 0L
            if (vector) stack.dropLast(1)
            val address = effectiveAddress(popIndex(stack, memory.indexType), ins.offset)
            simdMemory(memory, address, ins, lo, hi) { low, high -> stack.addLastV128(low, high) }
        }
        else -> {
            val signature = ins.operation
            val inputs = signature.inputs
            val start = stack.size - inputs.size
            val vectorA = inputs[0] === ValType.V128
            val vectorB = inputs.size > 1 && inputs[1] === ValType.V128
            val a0 = if (vectorA) stack.vectorLow(start) else stack.numericBits(start)
            val a1 = if (vectorA) stack.vectorHigh(start) else 0L
            val b0 = when {
                vectorB -> stack.vectorLow(start + 1)
                inputs.size > 1 -> stack.numericBits(start + 1)
                else -> 0L
            }
            val b1 = if (vectorB) stack.vectorHigh(start + 1) else 0L
            val c0 = if (inputs.size > 2) stack.vectorLow(start + 2) else 0L
            val c1 = if (inputs.size > 2) stack.vectorHigh(start + 2) else 0L
            stack.dropLast(inputs.size)
            val result = checkNotNull(signature.result)
            if (result === ValType.V128) {
                val low = simdHalf(ins, false, a0, a1, b0, b1, c0, c1, canonicalize)
                val high = simdHalf(ins, true, a0, a1, b0, b1, c0, c1, canonicalize)
                stack.addLastV128(low, high)
            } else {
                stack.addLastNumericBits(result.scalarTag, simdScalar(ins, a0, a1))
            }
        }
    }
}

private fun expand(word: Long, offset: Int, bits: Int, signed: Boolean): Long =
    packed(bits * 2) { i -> if (signed) signedLane(word, bits, i + offset) else lane(word, bits, i + offset) }

internal inline fun simdMemory(
    memory: MemoryInstance,
    address: Long,
    ins: Simd.Memory,
    low: Long,
    high: Long,
    result: (Long, Long) -> Unit,
) {
    if (ins.operation.memoryBytes == 16) memory.checkRange(address, 16)
    simdAccess(ins.operation, ins.lane, low, high, read = { delta, bytes ->
        val p = address + delta
        when (bytes) {
            1 -> memory.loadByte(p).toLong()
            2 -> memory.loadU16(p).toLong()
            4 -> memory.loadI32(p).toUInt().toLong()
            8 -> memory.loadI64(p)
            else -> error("invalid vector load")
        }
    }, write = { delta, bytes, value ->
        val p = address + delta
        when (bytes) {
            1 -> memory.storeByte(p, value.toInt())
            2 -> memory.storeI16(p, value.toInt())
            4 -> memory.storeI32(p, value.toInt())
            8 -> memory.storeI64(p, value)
            else -> error("invalid vector store")
        }
    }, result = result)
}

/** The backing store must check all 16 bytes before the first half of a vector store. */
internal inline fun simdAccess(
    operation: SimdOperator,
    index: Int,
    low: Long,
    high: Long,
    read: (delta: Int, bytes: Int) -> Long,
    write: (delta: Int, bytes: Int, value: Long) -> Unit,
    result: (Long, Long) -> Unit,
) {
    val bytes = operation.memoryBytes
    val bits = bytes * 8
    when (val op = operation.subOpcode) {
        0x00 -> result(read(0, 8), read(8, 8))
        0x0b -> {
            write(0, 8, low)
            write(8, 8, high)
        }
        in 0x01..0x06 -> {
            val input = read(0, 8)
            val width = 8 shl ((op - 1) / 2)
            result(expand(input, 0, width, op and 1 != 0), expand(input, 32 / width, width, op and 1 != 0))
        }
        in 0x58..0x5b -> write(0, bytes, lane(if (index * bits < 64) low else high, bits, index))
        else -> {
            val value = read(0, bytes)
            when (op) {
                in 0x07..0x0a -> {
                    val splat = packed(bits) { value }
                    result(splat, splat)
                }
                0x5c, 0x5d -> result(value, 0L)
                else -> if (index * bits < 64) result(replaceLane(low, bits, index, value), high)
                        else result(low, replaceLane(high, bits, index, value))
            }
        }
    }
}
