package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.*

/** Both dispatch paths use the validated segment, source and destination index spaces. */
internal fun execBulk(instance: Instance, op: Instr.Bulk, stack: RuntimeValueStack) {
    when (op) {
        is MemoryInit -> execMemoryInit(instance, op, stack)
        is DataDrop -> dataDrop(instance, op.dataSegment)
        is MemoryCopy -> execMemoryCopy(instance, op, stack)
        is MemoryFill -> execMemoryFill(instance, op, stack)
        is TableInit -> {
            val table = instance.tables[op.tableIndex]
            val segment = instance.elementSegments[op.elementIndex]
            val count = stack.removeLastI32().toUInt().toULong()
            val source = stack.removeLastI32().toUInt().toULong()
            val destination = popIndex(stack, table.indexType)
            checkTableRange(destination, count, table.size)
            checkTableRange(source, count, segment.size)
            table.initRange(segment, source.toInt(), destination.toInt(), count.toInt())
        }
        is ElementDrop -> {
            val segments = instance.elementSegments
            if (segments[op.elementIndex].isNotEmpty()) segments[op.elementIndex] = emptyArray()
        }
        is TableCopy -> {
            val dst = instance.tables[op.dstIndex]
            val src = instance.tables[op.srcIndex]
            val count = popIndex(stack, minimumIndexType(dst.indexType, src.indexType))
            val source = popIndex(stack, src.indexType)
            val destination = popIndex(stack, dst.indexType)
            checkTableRange(destination, count, dst.size)
            checkTableRange(source, count, src.size)
            dst.copyRange(src, source.toInt(), destination.toInt(), count.toInt())
        }
        is TableGrow -> {
            val table = instance.tables[op.tableIndex]
            val count = popIndex(stack, table.indexType)
            val value = stack.removeLast() as Value.Ref
            val result = if (count > Int.MAX_VALUE.toULong()) -1 else table.grow(count.toInt(), value)
            pushIndexResult(stack, table.indexType, result)
        }
        is TableSize -> {
            val table = instance.tables[op.tableIndex]
            pushIndex(stack, table.indexType, table.size.toULong())
        }
        is TableFill -> {
            val table = instance.tables[op.tableIndex]
            val count = popIndex(stack, table.indexType)
            val value = stack.removeLast() as Value.Ref
            val destination = popIndex(stack, table.indexType)
            checkTableRange(destination, count, table.size)
            table.fillRange(destination.toInt(), value, count.toInt())
        }
    }
}

private fun checkTableRange(start: ULong, count: ULong, size: Int) {
    if (start > size.toULong() || count > size.toULong() - start) {
        throw ExecutionTrap.oobTable(start.saturatedInt(), size)
    }
}
