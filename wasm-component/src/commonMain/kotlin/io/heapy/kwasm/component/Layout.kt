package io.heapy.kwasm.component

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.ValType.*

internal fun align(value: Int, boundary: Int): Int = (value + boundary - 1) and -boundary

internal fun discriminant(count: Int): Int = when {
    count <= 256 -> 1
    count <= 65536 -> 2
    else -> 4
}

/** Layout of one value in a memory32 canonical ABI, independent of host alignment. */
internal class Layout(
    val size: Int,
    val alignment: Int = size,
    val offsets: IntArray = intArrayOf(),
    val flat: List<ValType> = listOf(I32),
)

private fun join(a: ValType, b: ValType): ValType = when {
    a == b -> a
    (a == I32 || a == F32) && (b == I32 || b == F32) -> I32
    else -> I64
}

internal fun Wire.layout(): Layout = when (kind) {
    Kind.UNIT -> Layout(0, 1, flat = emptyList())
    Kind.BOOL, Kind.S8, Kind.U8 -> Layout(1)
    Kind.S16, Kind.U16 -> Layout(2)
    Kind.U64, Kind.S64 -> Layout(8, flat = listOf(I64))
    Kind.F32 -> Layout(4, flat = listOf(F32))
    Kind.F64 -> Layout(8, flat = listOf(F64))
    Kind.STRING, Kind.LIST, Kind.MAP -> Layout(8, 4, flat = listOf(I32, I32))
    Kind.FLAGS -> Layout(when {
        names.size <= 8 -> 1
        names.size <= 16 -> 2
        else -> 4
    })
    Kind.ENUM -> Layout(discriminant(names.size))
    Kind.RECORD, Kind.TUPLE -> {
        var alignment = 1
        var size = 0
        val offsets = IntArray(parts.size)
        val flat = mutableListOf<ValType>()
        for ((i, part) in parts.withIndex()) {
            val child = part.layout
            alignment = maxOf(alignment, child.alignment)
            offsets[i] = align(size, child.alignment)
            size = offsets[i] + child.size
            valid(size < 1 shl 28) { "record exceeds canonical element limit" }
            flat += child.flat
        }
        Layout(align(size, alignment), alignment, offsets, flat)
    }
    Kind.VARIANT, Kind.OPTION, Kind.RESULT -> {
        val width = discriminant(cases.size)
        val alignment = maxOf(width, cases.maxOf { it.layout.alignment })
        val offset = align(width, alignment)
        val size = align(offset + cases.maxOf { it.layout.size }, alignment)
        valid(size < 1 shl 28) { "variant exceeds canonical element limit" }
        val slots = mutableListOf<ValType>(I32)
        for (case in cases) {
            for ((i, value) in case.layout.flat.withIndex()) {
                if (i + 1 == slots.size) slots.add(value)
                else slots[i + 1] = join(slots[i + 1], value)
            }
        }
        Layout(size, alignment, intArrayOf(offset), slots)
    }
    else -> Layout(4)
}

internal fun Signature.coreSignature(lift: Boolean, options: Options): FuncType {
    valid(!options.async || async) { "async canonical option requires an async function type" }
    val lowerAsync = !lift && options.async
    val flatParams = params.flatMap { it.layout.flat }
    val flatResults = result.layout.flat
    val indirect = flatParams.size > (if (lowerAsync) 4 else 16)
    val resultPointer = flatResults.size > (if (lowerAsync) 0 else 1)
    val outParam = !lift && resultPointer
    val input = if (indirect) listOf(I32) else flatParams
    val output = when {
        options.async -> if (lowerAsync || options.callback != null) listOf(I32) else emptyList()
        outParam -> emptyList()
        resultPointer -> listOf(I32)
        else -> flatResults
    }
    val receivesPointers = params.any { it.hasPointer } || indirect
    val indirectResult = if (options.async && lift) flatResults.size > 16 else resultPointer
    options.requireStorage(
        memory = receivesPointers || result.hasPointer || indirectResult,
        realloc = if (lift) receivesPointers else result.hasPointer,
    )
    return FuncType(if (outParam) input + I32 else input, output)
}
