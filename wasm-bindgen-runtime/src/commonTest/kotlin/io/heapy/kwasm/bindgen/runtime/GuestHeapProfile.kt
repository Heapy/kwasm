package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.GcHeapStats
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.binary.ValType

/** Counts executed allocations. Different indexed reference types share the same physical layout. */
internal class GuestHeapProfile : ExecutionListener {
    private val arrays = mutableMapOf<String, Int>()
    private val structs = mutableMapOf<List<String>, Int>()
    private var elements = 0L

    override fun onArrayAllocated(type: ArrayType, length: Int) {
        val kind = type.field.storage.kind()
        arrays[kind] = (arrays[kind] ?: 0) + 1
        elements += length
    }

    override fun onStructAllocated(type: StructType) {
        val shape = type.fields.map { it.storage.kind() }
        structs[shape] = (structs[shape] ?: 0) + 1
    }

    fun report(compiler: String, stats: GcHeapStats) {
        val mixed = structs.filterKeys { shape -> "ref" in shape && shape.any { it != "ref" } }.values.sum()
        val refs = structs.entries.sumOf { (shape, count) -> shape.count { it == "ref" } * count }
        val fields = structs.entries.sumOf { (shape, count) -> shape.size * count }
        println("WasmGC compiler=$compiler $stats")
        println("arrays=${arrays.values.sum()} elements=$elements kinds=$arrays")
        println("structs=${structs.values.sum()} mixed=$mixed fields=$fields references=$refs")
        for ((shape, count) in structs.entries.sortedByDescending { it.value }) println("$count $shape")
    }

    private fun StorageType.kind(): String = when (this) {
        StorageType.I8 -> "i8"
        StorageType.I16 -> "i16"
        is StorageType.Value -> when (type) {
            is RefType, is ValType.Ref -> "ref"
            else -> type.toString()
        }
    }
}
