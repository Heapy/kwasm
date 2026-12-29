package io.heapy.kwasm

import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr.MemoryCopy
import io.heapy.kwasm.binary.Instr.MemoryFill
import io.heapy.kwasm.binary.Instr.MemoryInit
import io.heapy.kwasm.ir.IrInstruction
import io.heapy.kwasm.ir.halfBits
import io.heapy.kwasm.ir.halfFloat

internal fun effectiveAddress(address: ULong, offset: ULong): Long {
    val effective = address + offset
    if (effective < address || effective > Long.MAX_VALUE.toULong()) {
        throw ExecutionTrap.oobMemory(Long.MAX_VALUE, 1)
    }
    return effective.toLong()
}

internal fun executePlannedI32Load(memory: MemoryInstance, instruction: IrInstruction, rawAddress: Int): Int {
    val address = effectiveAddress(rawAddress.toUInt().toULong(), instruction.offset)
    return when (instruction.opcode) {
        0x28 -> memory.loadI32(address)
        0x2C -> memory.loadByte(address).toByte().toInt()
        0x2D -> memory.loadByte(address)
        0x2E -> memory.loadU16(address).toShort().toInt()
        0x2F -> memory.loadU16(address)
        else -> error("invalid planned i32 load")
    }
}

internal fun execLoad(instance: Instance, opcode: Int, memoryIndex: Int, offset: ULong, stack: RuntimeValueStack) {
    val mem = instance.memories[memoryIndex]
    val base = effectiveAddress(popIndex(stack, mem.indexType), offset)
    when (opcode) {
        0x28 -> stack.addLastI32(mem.loadI32(base))
        0x29 -> stack.addLastI64(mem.loadI64(base))
        0x30_FC -> stack.addLastF32(halfFloat(mem.loadU16(base)))
        0x2A -> stack.addLastF32(Float.fromBits(mem.loadI32(base)))
        0x2B -> stack.addLastF64(Double.fromBits(mem.loadI64(base)))
        0x2C -> stack.addLastI32(mem.loadByte(base).toByte().toInt())
        0x2D -> stack.addLastI32(mem.loadByte(base))
        0x2E -> stack.addLastI32(mem.loadU16(base).toShort().toInt())
        0x2F -> stack.addLastI32(mem.loadU16(base))
        0x30 -> stack.addLastI64(mem.loadByte(base).toByte().toLong())
        0x31 -> stack.addLastI64(mem.loadByte(base).toLong())
        0x32 -> stack.addLastI64(mem.loadU16(base).toShort().toLong())
        0x33 -> stack.addLastI64(mem.loadU16(base).toLong())
        0x34 -> stack.addLastI64(mem.loadI32(base).toLong())
        0x35 -> stack.addLastI64(mem.loadI32(base).toUInt().toLong())
        else -> throw ExecutionTrap(TrapKind.UNREACHABLE, "unsupported load opcode 0x${opcode.toString(16)}")
    }
}

internal fun execStore(instance: Instance, opcode: Int, memoryIndex: Int, offset: ULong, stack: RuntimeValueStack) {
    val bits = stack.removeLastNumericBits()
    val mem = instance.memories[memoryIndex]
    val base = effectiveAddress(popIndex(stack, mem.indexType), offset)
    when (opcode) {
        0x36, 0x38, 0x3E -> mem.storeI32(base, bits.toInt())
        0x37, 0x39 -> mem.storeI64(base, bits)
        0x3A, 0x3C -> mem.storeByte(base, bits.toInt())
        0x31_FC -> mem.storeI16(base, halfBits(Float.fromBits(bits.toInt()).toDouble()))
        0x3B, 0x3D -> mem.storeI16(base, bits.toInt())
        else -> throw ExecutionTrap(TrapKind.UNREACHABLE, "unsupported store opcode 0x${opcode.toString(16)}")
    }
}

internal fun execMemorySize(
    instance: Instance,
    memoryIndex: Int,
    stack: RuntimeValueStack,
) {
    val memory = instance.memories[memoryIndex]
    when (memory.indexType) {
        IndexType.I32 -> stack.addLastI32(memory.sizeInPages.toInt())
        IndexType.I64 -> stack.addLastI64(memory.sizeInPages.toLong())
    }
}

internal fun execMemoryGrow(
    instance: Instance,
    memoryIndex: Int,
    stack: RuntimeValueStack,
) {
    val memory = instance.memories[memoryIndex]
    when (memory.indexType) {
        IndexType.I32 -> stack.addLastI32(memory.grow(stack.removeLastI32().toUInt().toLong()).toInt())
        IndexType.I64 -> stack.addLastI64(memory.grow(stack.removeLastI64()))
    }
}

internal fun dataDrop(instance: Instance, segIdx: Int) {
    val seg = instance.dataSegments[segIdx]
    if (seg.rawInit.isNotEmpty()) instance.dataSegments[segIdx] = seg.dropped()
}

internal fun execMemoryCopy(instance: Instance, ins: MemoryCopy, stack: RuntimeValueStack) {
    val dst = instance.memories[ins.dstIndex]
    val src = instance.memories[ins.srcIndex]
    val lengthType = minimumIndexType(dst.indexType, src.indexType)
    val count = popIndex(stack, lengthType)
    val source = popIndex(stack, src.indexType)
    val destination = popIndex(stack, dst.indexType)
    if (
        source > src.byteSize.toULong() ||
        count > src.byteSize.toULong() - source
    ) {
        throw ExecutionTrap.oobMemory(source.saturatedLong(), count.saturatedLong())
    }
    if (
        destination > dst.byteSize.toULong() ||
        count > dst.byteSize.toULong() - destination
    ) {
        throw ExecutionTrap.oobMemory(destination.saturatedLong(), count.saturatedLong())
    }
    dst.copyFrom(src, source.toLong(), destination.toLong(), count.toLong())
}

internal fun execMemoryFill(instance: Instance, ins: MemoryFill, stack: RuntimeValueStack) {
    val mem = instance.memories[ins.memoryIndex]
    val count = popIndex(stack, mem.indexType)
    val v = stack.removeLastI32().toByte()
    val destination = popIndex(stack, mem.indexType)
    if (
        destination > mem.byteSize.toULong() ||
        count > mem.byteSize.toULong() - destination
    ) {
        throw ExecutionTrap.oobMemory(destination.saturatedLong(), count.saturatedLong())
    }
    mem.fill(destination.toLong(), count.toLong(), v)
}

internal fun execMemoryInit(instance: Instance, ins: MemoryInit, stack: RuntimeValueStack) {
    val count = stack.removeLastI32().toUInt().toULong()
    val source = stack.removeLastI32().toUInt().toULong()
    val seg = instance.dataSegments.getOrNull(ins.dataSegment)
        ?: throw ExecutionTrap(TrapKind.UNDEFINED_ELEMENT, "unknown data segment ${ins.dataSegment}")
    val mem = instance.memories[ins.memoryIndex]
    val destination = popIndex(stack, mem.indexType)
    if (
        source > seg.rawInit.size.toULong() ||
        count > seg.rawInit.size.toULong() - source ||
        destination > mem.byteSize.toULong() ||
        count > mem.byteSize.toULong() - destination
    ) {
        throw ExecutionTrap.oobMemory(destination.saturatedLong(), count.saturatedLong())
    }
    mem.store(destination.toLong(), seg.rawInit, source.toInt(), count.toInt())
}

internal fun popIndex(stack: RuntimeValueStack, type: IndexType): ULong = when (type) {
    IndexType.I32 -> stack.removeLastI32().toUInt().toULong()
    IndexType.I64 -> stack.removeLastI64().toULong()
}

internal fun pushIndex(stack: RuntimeValueStack, type: IndexType, value: ULong) {
    when (type) {
        IndexType.I32 -> stack.addLastI32(value.toUInt().toInt())
        IndexType.I64 -> stack.addLastI64(value.toLong())
    }
}

internal fun pushIndexResult(stack: RuntimeValueStack, type: IndexType, result: Int) {
    when (type) {
        IndexType.I32 -> stack.addLastI32(result)
        IndexType.I64 -> stack.addLastI64(result.toLong())
    }
}

internal fun minimumIndexType(left: IndexType, right: IndexType): IndexType =
    if (left == IndexType.I32 || right == IndexType.I32) IndexType.I32 else IndexType.I64

internal fun ULong.saturatedInt(): Int =
    if (this > Int.MAX_VALUE.toULong()) Int.MAX_VALUE else toInt()

internal fun ULong.saturatedLong(): Long =
    if (this > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else toLong()
