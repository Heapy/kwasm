package io.heapy.kwasm

import io.heapy.kwasm.binary.StorageType
import io.heapy.kwasm.binary.StructType

/**
 * Deterministic guest charges, independent of host headers, pointer compression and GC timing.
 * Include an object charge even for empty arrays and structs.
 */
@InternalKwasmApi
public object GcHeapCost {
    private const val HEADER = 16L

    public fun array(storage: StorageType, size: Int): Long = HEADER + size.toLong() * storage.slotKind().width
    public fun struct(type: StructType): Long = type.layout.cost
    public fun exception(arguments: Int): Long = HEADER + arguments * 16L

    internal fun layout(words: Int, references: Int): Long = HEADER + 8L * (words + references)
}
