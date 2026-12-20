package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr.Simd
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
    val op = ins.operation.subOpcode
    val bytes = ins.operation.memoryBytes
    val bits = bytes * 8
    when (op) {
        0x00 -> {
            memory.checkRange(address, 16)
            result(memory.loadI64(address), memory.loadI64(address + 8))
        }
        0x0b -> {
            // Validate both halves before the first write.
            memory.checkRange(address, 16)
            memory.storeI64(address, low)
            memory.storeI64(address + 8, high)
        }
        in 0x01..0x06 -> {
            val input = memory.loadI64(address)
            val width = 8 shl ((op - 1) / 2)
            result(expand(input, 0, width, op and 1 != 0), expand(input, 32 / width, width, op and 1 != 0))
        }
        in 0x58..0x5b -> {
            val value = lane(if (ins.lane * bits < 64) low else high, bits, ins.lane)
            when (bytes) {
                1 -> memory.storeByte(address, value.toInt())
                2 -> memory.storeI16(address, value.toInt())
                4 -> memory.storeI32(address, value.toInt())
                8 -> memory.storeI64(address, value)
            }
        }
        else -> {
            val value = when (bytes) {
                1 -> memory.loadByte(address).toLong()
                2 -> memory.loadU16(address).toLong()
                4 -> memory.loadI32(address).toUInt().toLong()
                8 -> memory.loadI64(address)
                else -> error("invalid vector load")
            }
            when (op) {
                in 0x07..0x0a -> {
                    val splat = packed(bits) { value }
                    result(splat, splat)
                }
                0x5c, 0x5d -> result(value, 0L)
                else -> if (ins.lane * bits < 64) result(replaceLane(low, bits, ins.lane, value), high)
                        else result(low, replaceLane(high, bits, ins.lane, value))
            }
        }
    }
}
