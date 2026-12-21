package io.heapy.kwasm

import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.valueTypesEquivalent

/** A table instance holding references from one WebAssembly reference hierarchy. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class TableInstance(
    initial: TableType,
    internal val typeContext: Module? = null,
) {
    internal var budget: StorageBudget? = null
    internal val capacity: Int get() = entries.size
    private val minimum: Int = checkedTableSize(initial.limits.min)
    public val indexType: IndexType = initial.limits.indexType
    public val elementType: RefType = initial.element
    private var uninitialized: Int = if (elementType.nullable) 0 else minimum

    init {
        val heap = elementType.heap
        require(heap !is HeapType.Index || typeContext?.types?.getOrNull(heap.value) != null) {
            "a table with concrete element type $elementType requires its defining module and type"
        }
    }

    private var entries: Array<Value.Ref> =
        try {
            val empty = nullValue(elementType.heap, typeContext)
            Array(minimum) { empty }
        } catch (failure: Error) {
            throw InstantiationFailure(
                "table minimum $minimum elements cannot be allocated by this backend",
                failure,
            )
        }

    /**
     * A defensive copy of all live slots. Non-null tables must be fully initialized.
     * Mutating the returned array cannot bypass [set]'s element-type check.
     */
    public val refs: Array<Value.Ref>
        get() {
            check(uninitialized == 0) { "table has $uninitialized uninitialized elements" }
            return entries.copyOfRange(0, size)
        }
    public var size: Int = minimum
        private set
    private val declaredMaximum: ULong? = initial.limits.max

    /** Maximum representable by the backing array. Linking uses the full declared bound. */
    public val max: Int? = declaredMaximum?.let { maximum ->
        minOf(maximum, Int.MAX_VALUE.toULong()).toInt()
    }

    internal fun checkImport(import: Import, expected: TableType, module: Module, deferred: Boolean = false) {
        if (!deferred && uninitialized != 0) {
            throw LinkException("table has $uninitialized uninitialized elements", import.module, import.field)
        }
        val limits = expected.limits
        if (
            indexType != limits.indexType || size.toULong() < limits.min ||
            (limits.max != null && (declaredMaximum == null || declaredMaximum > limits.max)) ||
            !valueTypesEquivalent(module, expected.element, typeContext, elementType)
        ) {
            throw LinkException(
                "incompatible import: expected table type $expected, found runtime table",
                import.module,
                import.field,
            )
        }
    }

    internal fun visitReferences(trace: HeapTrace) {
        for (i in 0 until size) trace.value(entries[i])
    }

    public fun get(i: Int): Value.Ref {
        if (i < 0 || i >= size) throw ExecutionTrap.oobTable(i, size)
        val value = entries[i]
        check(uninitialized == 0 || !value.isNullRef()) { "table index $i has not been initialized" }
        return value
    }

    public fun set(i: Int, v: Value.Ref) {
        if (i < 0 || i >= size) throw ExecutionTrap.oobTable(i, size)
        requireReferenceType(v)
        if (uninitialized != 0 && entries[i].isNullRef()) uninitialized--
        entries[i] = v
        budget?.heapGuard?.valid = false
    }

    /** table.init has checked both ranges and validated the segment type against this table. */
    internal fun initRange(source: Array<Value.Ref>, offset: Int, destination: Int, count: Int) {
        source.copyInto(entries, destination, offset, offset + count)
        budget?.heapGuard?.valid = false
    }

    /** The validator checked subtyping. Both tables are initialized and both ranges checked. */
    internal fun copyRange(source: TableInstance, offset: Int, destination: Int, count: Int) {
        // copyInto supports overlap even when two imported indices alias the same table.
        source.entries.copyInto(entries, destination, offset, offset + count)
        budget?.heapGuard?.valid = false
    }

    /** Used by table initialization and by table.fill after the range check. */
    internal fun fillRange(destination: Int, value: Value.Ref, count: Int) {
        if (count == 0) return
        requireReferenceType(value)
        if (uninitialized != 0) {
            // Before linking, only the declaration initializer can take this path.
            check(destination == 0 && count == size)
            uninitialized = 0
        }
        entries.fill(value, destination, destination + count)
        budget?.heapGuard?.valid = false
    }

    /** Grow by [delta], filling new slots with [value]. Returns old size or -1. */
    public fun grow(delta: Int, value: Value.Ref): Int {
        val oldSize = size
        if (delta < 0 || delta > Int.MAX_VALUE - oldSize) return -1
        requireReferenceType(value)
        if (delta == 0) return oldSize
        val newSize = oldSize + delta
        val oldCapacity = entries.size
        val available = budget?.availableTableElements() ?: Long.MAX_VALUE
        val limit = minOf(max ?: Int.MAX_VALUE, oldSize + minOf(available, (Int.MAX_VALUE - oldSize).toLong()).toInt())
        if (newSize > limit) return -1
        if (newSize > entries.size) {
            // Amortize repeated small grows. Retry without speculative capacity if necessary.
            val extra = minOf(maxOf(oldSize / 2, 8), limit - oldSize)
            val capacity = maxOf(newSize, oldSize + extra)
            val grown = allocate(capacity) ?: if (capacity > newSize) allocate(newSize) else null
            if (grown == null) return -1
            entries.copyInto(grown, endIndex = oldSize)
            grown.fill(value, oldSize, newSize)
            // Spare slots must never retain a guest object.
            grown.fill(Value.NULL_GC, newSize, grown.size)
            @Suppress("UNCHECKED_CAST")
            entries = grown as Array<Value.Ref>
        } else {
            entries.fill(value, oldSize, newSize)
        }
        size = newSize
        budget?.heapGuard?.valid = false
        budget?.resizeTable(delta, entries.size - oldCapacity)
        return oldSize
    }

    private fun allocate(capacity: Int): Array<Value.Ref?>? =
        try {
            arrayOfNulls<Value.Ref>(capacity)
        } catch (_: Error) {
            null
        }

    internal fun prepareSnapshotRefs(snapshotRefs: List<Value.Ref>): PreparedStorage {
        if (snapshotRefs.size < minimum || (max != null && snapshotRefs.size > max)) {
            throw SnapshotStateException(
                "table snapshot has ${snapshotRefs.size} elements; permitted range is " +
                    "$minimum..${max ?: Int.MAX_VALUE}",
            )
        }
        snapshotRefs.forEachIndexed { index, value ->
            if (!accepts(value)) {
                throw SnapshotStateException(
                    "table snapshot element $index has the wrong reference type for $elementType",
                )
            }
        }
        val restored = snapshotRefs.toTypedArray()
        return PreparedStorage {
            budget?.resizeTable(restored.size - size, restored.size - entries.size)
            entries = restored
            size = restored.size
            uninitialized = 0
        }
    }

    private fun accepts(value: Value.Ref): Boolean =
        value.matchesReference(elementType, typeContext)

    private fun requireReferenceType(value: Value.Ref) {
        require(accepts(value)) {
            "reference $value does not match table element type $elementType"
        }
    }
}

private fun checkedTableSize(elements: ULong): Int {
    if (elements > Int.MAX_VALUE.toULong()) {
        throw InstantiationFailure(
            "table minimum $elements exceeds this runtime backend's ${Int.MAX_VALUE}-element limit",
        )
    }
    return elements.toInt()
}
