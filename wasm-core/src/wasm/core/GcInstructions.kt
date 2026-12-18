package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.Instr.Gc
import io.heapy.kwasm.binary.SlotKind
import io.heapy.kwasm.binary.slotKind

/** Cast branches run in the control dispatcher. All other WasmGC operations finish synchronously. */
internal fun execGc(
    instance: Instance,
    stack: RuntimeValueStack,
    instruction: Gc,
    initializing: Boolean = false,
) {
    val module = instance.module
    val origin = instance.gcOwner

    when (instruction.subOpcode) {
        0, 1 -> {
            val defaults = instruction.subOpcode == 1
            val struct = instance.newStruct(instruction.firstIndex, defaults, if (initializing) stack else null)
            if (!defaults) {
                for (i in struct.indices.reversed()) struct.popFrom(i, stack, origin)
            }
            stack.addLast(Value.Ref.Gc(struct))
        }
        in 2..4 -> {
            val struct = requireStruct(stack.removeLast())
            struct.pushTo(instruction.secondIndex, stack, signed = instruction.subOpcode == 3)
        }
        5 -> {
            val struct = requireStruct(stack[stack.lastIndex - 1])
            struct.popFrom(instruction.secondIndex, stack, origin)
            stack.dropLast(1)
        }
        6, 7, 8 -> {
            val length = if (instruction.subOpcode == 8) instruction.count else stack.removeLastI32()
            val array = instance.newArray(
                instruction.firstIndex,
                length,
                defaults = instruction.subOpcode == 7,
                constants = if (initializing) stack else null,
            )
            when (instruction.subOpcode) {
                6 -> array.fill(stack.removeLast(), origin = origin)
                8 -> for (i in array.indices.reversed()) array.popFrom(i, stack, origin)
            }
            stack.addLast(Value.Ref.Gc(array))
        }
        9, 10 -> {
            val count = stack.removeLastI32()
            val offset = stack.removeLastI32()
            val array = if (instruction.subOpcode == 9) {
                val bytes = instance.dataSegments[instruction.secondIndex].rawInit
                val type = module.types[instruction.firstIndex] as ArrayType
                checkDataRange(type.field.storage.slotKind(), bytes.size, offset, count)
                instance.newArray(instruction.firstIndex, count).also {
                    it.readBytes(bytes, offset, 0, count, canonicalize = false)
                }
            } else {
                val segment = instance.elementSegments[instruction.secondIndex]
                checkElementRange(segment.size, offset, count)
                instance.newArray(instruction.firstIndex, count).also { target ->
                    repeat(count) { target.putReference(it, segment[offset + it], origin) }
                }
            }
            stack.addLast(Value.Ref.Gc(array))
        }
        in 11..13 -> {
            val index = stack.removeLastI32()
            val array = popArray(stack)
            checkArrayIndex(array, index)
            array.pushTo(index, stack, signed = instruction.subOpcode == 12)
        }
        14 -> {
            val index = stack.getI32(stack.lastIndex - 1)
            val array = requireArray(stack[stack.lastIndex - 2])
            checkArrayIndex(array, index)
            array.popFrom(index, stack, origin)
            stack.dropLast(2)
        }
        15 -> stack.addLastI32(popArray(stack).size)
        16 -> {
            val count = stack.removeLastI32()
            val value = stack.removeLast()
            val destination = stack.removeLastI32()
            val array = popArray(stack)
            checkArrayRange(array, destination, count)
            array.fill(value, destination, destination + count, origin)
        }
        17 -> {
            val count = stack.removeLastI32()
            val sourceOffset = stack.removeLastI32()
            val source = popArray(stack)
            val destinationOffset = stack.removeLastI32()
            val destination = popArray(stack)
            checkArrayRange(source, sourceOffset, count)
            checkArrayRange(destination, destinationOffset, count)
            source.copyInto(destination, destinationOffset, sourceOffset, count, origin)
        }
        18, 19 -> {
            val count = stack.removeLastI32()
            val sourceOffset = stack.removeLastI32()
            val destinationOffset = stack.removeLastI32()
            val destination = popArray(stack)
            checkArrayRange(destination, destinationOffset, count)
            if (instruction.subOpcode == 18) {
                val bytes = instance.dataSegments[instruction.secondIndex].rawInit
                checkDataRange(destination.kind, bytes.size, sourceOffset, count)
                destination.readBytes(bytes, sourceOffset, destinationOffset, count, canonicalize = false)
            } else {
                val segment = instance.elementSegments[instruction.secondIndex]
                checkElementRange(segment.size, sourceOffset, count)
                repeat(count) { index ->
                    destination.putReference(destinationOffset + index, segment[sourceOffset + index], origin)
                }
            }
        }
        20, 21 -> {
            val value = stack.removeLast() as Value.Ref
            val target = instruction.targetType!!
            stack.addLastI32(if (module.referenceMatches(value, target)) 1 else 0)
        }
        22, 23 -> {
            val value = stack.removeLast() as Value.Ref
            val target = instruction.targetType!!
            if (!module.referenceMatches(value, target)) throw ExecutionTrap.castFailure()
            stack.addLast(value)
        }
        26 -> stack.addLast((stack.removeLast() as Value.Ref).internalizeExtern())
        27 -> stack.addLast((stack.removeLast() as Value.Ref).externalizeAny())
        28 -> stack.addLastI31(stack.removeLastI32())
        29, 30 -> {
            val value = stack.removeLastI31()
            stack.addLastI32(if (instruction.subOpcode == 29) value else value and 0x7FFF_FFFF)
        }
        else -> throw ExecutionTrap(
            TrapKind.UNREACHABLE_PARENT,
            "unknown GC opcode ${instruction.subOpcode}",
        )
    }
}

private fun requireStruct(value: Value): StructObject {
    val reference = value as? Value.Ref.Gc ?: throw ExecutionTrap.castFailure()
    val obj = reference.value ?: throw ExecutionTrap.nullReference()
    return obj as? StructObject ?: throw ExecutionTrap.castFailure()
}

private fun popArray(stack: RuntimeValueStack): ArrayObject = requireArray(stack.removeLast())

private fun requireArray(value: Value): ArrayObject {
    val reference = value as? Value.Ref.Gc ?: throw ExecutionTrap.castFailure()
    val obj = reference.value ?: throw ExecutionTrap.nullReference()
    return obj as? ArrayObject ?: throw ExecutionTrap.castFailure()
}

private fun checkElementRange(size: Int, offset: Int, count: Int) {
    if (offset < 0 || count < 0 || offset > size - count) {
        throw ExecutionTrap.oobTable(offset, size)
    }
}

private fun checkArrayIndex(array: ArrayObject, index: Int) {
    if (index !in array.indices) throw ExecutionTrap.arrayOutOfBounds(index, array.size)
}

private fun checkArrayRange(array: ArrayObject, offset: Int, count: Int) {
    if (offset < 0 || count < 0 || offset > array.size - count) {
        throw ExecutionTrap.arrayOutOfBounds(offset, array.size)
    }
}

private fun checkDataRange(kind: SlotKind, size: Int, offset: Int, count: Int) {
    val byteCount = count.toUInt().toLong() * kind.width
    val start = offset.toUInt().toLong()
    if (start + byteCount > size) {
        throw ExecutionTrap.oobMemory(start, byteCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
}
