package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.SlotKind
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.slotKind
import io.heapy.kwasm.ir.IrInstruction

/** Publish a fully initialized object before an observer can trigger a nested heap trace. */
private fun RuntimeValueStack.pushAllocation(instance: Instance, value: GcObject) {
    addLast(Value.Ref.Gc(value))
    val listener = instance.store.config.listener ?: return
    val type = instance.module.types[value.typeIndex]
    when (value) {
        is ArrayObject -> listener.onArrayAllocated(type as ArrayType, value.size)
        is StructObject -> listener.onStructAllocated(type as StructType)
    }
}

internal fun execGc(
    instance: Instance,
    stack: RuntimeValueStack,
    op: IrInstruction,
    body: List<Instr>,
    pc: Int,
) {
    val sub = op.subOpcode
    val immediate = op.immediate
    val origin = instance.gcOwner

    when (sub) {
        0, 1, 32, 33 -> {
            val defaults = sub == 1 || sub == 33
            // Reserve while both descriptor and initializer fields remain visible to the heap trace.
            val descriptor = if (sub >= 32) stack.requireDescriptor() else null
            val struct = instance.newStruct(immediate, defaults)
            if (descriptor != null) {
                stack.dropLast(1)
                struct.initializeDescriptor(descriptor)
            }
            if (!defaults) {
                for (i in struct.indices.reversed()) struct.popFrom(i, stack, origin)
            }
            stack.pushAllocation(instance, struct)
        }
        in 2..4 -> {
            val struct = requireStruct(stack.removeLast())
            struct.pushTo(immediate, stack, signed = sub == 3)
        }
        5 -> {
            val struct = requireStruct(stack[stack.lastIndex - 1])
            struct.popFrom(immediate, stack, origin)
            stack.dropLast(1)
        }
        6, 7, 8 -> {
            val length = if (sub == 8) (body[pc] as Instr.ArrayNewFixed).count.toInt() else stack.removeLastI32()
            val array = instance.newArray(immediate, length, defaults = sub == 7)
            when (sub) {
                6 -> array.fill(stack.removeLast(), origin = origin)
                8 -> for (i in array.indices.reversed()) array.popFrom(i, stack, origin)
            }
            stack.pushAllocation(instance, array)
        }
        9, 10 -> {
            val count = stack.removeLastI32()
            val offset = stack.removeLastI32()
            val array = if (sub == 9) {
                val bytes = instance.dataSegments[(body[pc] as Instr.ArrayNewData).dataSegment].rawInit
                val type = instance.module.types[immediate] as ArrayType
                checkDataRange(type.field.storage.slotKind(), bytes.size, offset, count)
                instance.newArray(immediate, count).also {
                    it.readBytes(bytes, offset, 0, count)
                }
            } else {
                val segment = instance.elementSegments[(body[pc] as Instr.ArrayNewElem).elementSegment]
                checkElementRange(segment.size, offset, count)
                instance.newArray(immediate, count).also { target ->
                    repeat(count) { target.putReference(it, segment[offset + it], origin) }
                }
            }
            stack.pushAllocation(instance, array)
        }
        in 11..13 -> {
            val index = stack.removeLastI32()
            val array = popArray(stack)
            checkArrayIndex(array, index)
            array.pushTo(index, stack, signed = sub == 12)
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
            if (sub == 18) {
                val bytes = instance.dataSegments[immediate].rawInit
                checkDataRange(destination.kind, bytes.size, sourceOffset, count)
                destination.readBytes(bytes, sourceOffset, destinationOffset, count)
            } else {
                val segment = instance.elementSegments[immediate]
                checkElementRange(segment.size, sourceOffset, count)
                repeat(count) { index ->
                    destination.putReference(destinationOffset + index, segment[sourceOffset + index], origin)
                }
            }
        }
        in 20..23 -> {
            val check = body[pc] as Instr.RefCheck
            val matches = stack.lastMatchesReference(instance.module, check.targetType)
            when (check) {
                is Instr.RefCast -> if (!matches) throw ExecutionTrap.castFailure()
                is Instr.RefTest -> {
                    stack.dropLast(1)
                    stack.addLastI32(if (matches) 1 else 0)
                }
            }
        }
        34 -> stack.addLast(checkNotNull(requireStruct(stack.removeLast()).descriptor))
        35, 36 -> if (!stack.castDescriptor(sub == 36)) throw ExecutionTrap(TrapKind.DESCRIPTOR_CAST_FAILURE)
        26 -> stack.addLast((stack.removeLast() as Value.Ref).internalizeExtern())
        27 -> stack.addLast((stack.removeLast() as Value.Ref).externalizeAny())
        28 -> stack.addLastI31(stack.removeLastI32())
        29, 30 -> {
            val value = stack.removeLastI31()
            stack.addLastI32(if (sub == 29) value else value and 0x7FFF_FFFF)
        }
        else -> throw ExecutionTrap(
            TrapKind.UNREACHABLE_PARENT,
            "unknown GC opcode $sub",
        )
    }
}

private fun RuntimeValueStack.requireDescriptor(): Value.Ref.Gc {
    val reference = last() as Value.Ref.Gc
    if (reference.value == null) throw ExecutionTrap(TrapKind.NULL_DESCRIPTOR)
    return reference
}

internal fun RuntimeValueStack.castDescriptor(nullable: Boolean): Boolean {
    val descriptor = requireDescriptor()
    dropLast(1)
    val source = last()
    if (source.isNullRef()) return nullable
    val actual = (source as? Value.Ref.Gc)?.value as? StructObject ?: return false
    return actual.descriptor?.value === descriptor.value
}

private fun requireStruct(value: Value): StructObject {
    val reference = value as? Value.Ref.Gc ?: throw ExecutionTrap.castFailure()
    val obj = reference.value ?: throw ExecutionTrap.nullReference()
    return obj as? StructObject ?: throw ExecutionTrap.castFailure()
}

internal fun popArray(stack: RuntimeValueStack): ArrayObject = requireArray(stack.removeLast())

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
    if (!array.containsIndex(index)) throw ExecutionTrap.arrayOutOfBounds(index, array.size)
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
