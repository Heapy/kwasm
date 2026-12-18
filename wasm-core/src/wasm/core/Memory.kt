package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.valueTypeSubtypeAcross
import io.heapy.kwasm.binary.valueTypesEquivalent

/**
 * A linear memory instance. Backed by a growable [ByteArray].
 *
 * WebAssembly linear memory is byte-addressable, little-endian, and grows in
 * 64 KiB pages. Scalar access supports unaligned addresses.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class MemoryInstance(initial: MemoryType) {
    internal var budget: StorageBudget? = null
    private val minimumPages: ULong = initial.limits.min
    public val indexType: IndexType = initial.limits.indexType
    public val sizeInPages: ULong get() = (byteSize / PAGE_SIZE).toULong()
    public val maxPages: ULong? = initial.limits.max
    private var bytes: ByteArray =
        try {
            ByteArray(initialByteSize(minimumPages))
        } catch (failure: Error) {
            throw InstantiationFailure(
                "memory minimum $minimumPages pages cannot be allocated by this backend",
                failure,
            )
        }

    /** Guest-visible size. Unused capacity must never satisfy an address check. */
    public var byteSize: Int = bytes.size
        private set
    internal val capacityPages: Int get() = bytes.size / PAGE_SIZE
    internal val buffer: ByteArray get() = bytes
    private val pageLimit = minOf(
        maxPages ?: DEFAULT_MAX_PAGES, HARD_MAX_PAGES, (Int.MAX_VALUE / PAGE_SIZE).toULong(),
    ).toInt()

    /**
     * Borrow exactly the live range. This may trim spare capacity. Every successful
     * nonzero grow or restore detaches earlier borrows. Prefer [loadInto] or [store]
     * when crossing a suspension point or growing frequently.
     */
    public fun borrowBytes(): ByteArray {
        if (bytes.size != byteSize) replaceBuffer(bytes.copyOf(byteSize), byteSize)
        return bytes
    }

    /** Grow by [delta] pages. Returns the old page count, or -1 without mutation on failure. */
    public fun grow(delta: Int): Int {
        val old = byteSize / PAGE_SIZE
        if (delta == 0) return old
        val available = budget?.availableMemoryPages() ?: Long.MAX_VALUE
        if (delta < 0 || delta > pageLimit - old || delta > available) return -1
        val required = old + delta
        val newSize = required * PAGE_SIZE
        if (newSize <= bytes.size) {
            bytes.fill(0, byteSize, newSize)
            replaceBuffer(bytes, newSize)
        } else {
            // Reserve at most half the old capacity, never beyond the declaration or
            // the remaining store allowance. Allocation pressure can refuse just the spare.
            val ceiling = old + minOf(available, (pageLimit - old).toLong()).toInt()
            val preferred = minOf(ceiling, maxOf(required, capacityPages + capacityPages / 2))
            val replacement = allocate(preferred)
                ?: (if (preferred > required) allocate(required) else null)
                ?: return -1
            bytes.copyInto(replacement, endIndex = byteSize)
            replaceBuffer(replacement, newSize)
        }
        return old
    }

    private fun allocate(pages: Int): ByteArray? = try {
        ByteArray(pages * PAGE_SIZE)
    } catch (_: Error) {
        null
    }

    private fun replaceBuffer(replacement: ByteArray, newSize: Int) {
        budget?.resizeMemory((newSize - byteSize) / PAGE_SIZE, replacement.size / PAGE_SIZE - capacityPages)
        bytes = replacement
        byteSize = newSize
    }

    public fun checkRange(addr: Long, len: Int) {
        if (len < 0 || addr < 0 || addr > byteSize.toLong() - len.toLong()) {
            throw ExecutionTrap.oobMemory(addr, len)
        }
    }

    public fun load(addr: Long, len: Int): ByteArray {
        checkRange(addr, len)
        val a = addr.toInt()
        return bytes.copyOfRange(a, a + len)
    }

    /** Copy a guest range into an existing host buffer. Check both ends before writing. */
    public fun loadInto(
        addr: Long,
        destination: ByteArray,
        destinationOffset: Int = 0,
        length: Int = destination.size - destinationOffset,
    ) {
        require(destinationOffset in 0..destination.size && length in 0..destination.size - destinationOffset)
        checkRange(addr, length)
        bytes.copyInto(destination, destinationOffset, addr.toInt(), addr.toInt() + length)
    }

    /** Copy a host range into guest memory without slicing the input. */
    public fun store(
        addr: Long,
        data: ByteArray,
        sourceOffset: Int = 0,
        length: Int = data.size - sourceOffset,
    ) {
        require(sourceOffset in 0..data.size && length in 0..data.size - sourceOffset)
        checkRange(addr, length)
        data.copyInto(bytes, addr.toInt(), sourceOffset, sourceOffset + length)
    }

    /** Internal codecs may read only [len] bytes at the supplied offset during this call. */
    @InternalKwasmApi
    public fun <T> readRegion(addr: Long, len: Int, read: (ByteArray, Int, Int) -> T): T {
        checkRange(addr, len)
        return read(bytes, addr.toInt(), len)
    }

    public fun fill(addr: Long, length: Int, value: Byte) {
        checkRange(addr, length)
        bytes.fill(value, addr.toInt(), addr.toInt() + length)
    }

    /** Offsets and count have already been checked in the unsigned guest index space. */
    internal fun copyFrom(source: MemoryInstance, src: Int, dst: Int, count: Int) {
        source.bytes.copyInto(bytes, dst, src, src + count)
    }

    public fun loadByte(addr: Long): Int {
        checkRange(addr, 1)
        return bytes[addr.toInt()].toInt() and 255
    }

    public fun loadU16(addr: Long): Int {
        checkRange(addr, 2)
        return bytes.readHalfWord(addr.toInt())
    }

    public fun loadI32(addr: Long): Int {
        checkRange(addr, 4)
        return bytes.readWord(addr.toInt())
    }

    public fun loadI64(addr: Long): Long {
        checkRange(addr, 8)
        return bytes.readDoubleWord(addr.toInt())
    }

    public fun storeByte(addr: Long, v: Int) {
        checkRange(addr, 1)
        bytes[addr.toInt()] = v.toByte()
    }

    public fun storeI16(addr: Long, v: Int) {
        checkRange(addr, 2)
        bytes.writeHalfWord(addr.toInt(), v)
    }

    public fun storeI32(addr: Long, v: Int) {
        checkRange(addr, 4)
        bytes.writeWord(addr.toInt(), v)
    }

    public fun storeI64(addr: Long, v: Long) {
        checkRange(addr, 8)
        bytes.writeDoubleWord(addr.toInt(), v)
    }

    internal fun validateSnapshotMemory(snapshot: RuntimeMemorySnapshot) {
        if (snapshot.size % PAGE_SIZE != 0) {
            throw SnapshotStateException(
                "memory byte length ${snapshot.size} is not a multiple of the $PAGE_SIZE-byte page size",
            )
        }
        val pages = (snapshot.size / PAGE_SIZE).toULong()
        val maximum = maxPages ?: DEFAULT_MAX_PAGES
        if (pages < minimumPages || pages > maximum || pages > HARD_MAX_PAGES) {
            throw SnapshotStateException(
                "memory snapshot has $pages pages; permitted range is " +
                    "$minimumPages..${minOf(maximum, HARD_MAX_PAGES)}",
            )
        }
    }

    /** Only an unpublished instance can reuse its private initial allocation. */
    internal fun prepareSnapshotBytes(snapshot: RuntimeMemorySnapshot, freshInstance: Boolean): PreparedStorage {
        val replacement = if (freshInstance && bytes.size == snapshot.size) {
            bytes.also { snapshot.copyInto(it, 0) }
        } else {
            snapshot.bytes()
        }
        return PreparedStorage { replaceBuffer(replacement, replacement.size) }
    }

    public companion object {
        public const val PAGE_SIZE: Int = 65536
        public val DEFAULT_MAX_PAGES: ULong = 65536uL
        public val HARD_MAX_PAGES: ULong = 65536uL
    }
}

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
            val empty = initialNullReference(elementType, typeContext)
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

    internal fun checkImport(import: Import, expected: TableType, module: Module) {
        if (uninitialized != 0) {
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

/**
 * A typed global. Numeric and nullable globals start at their Wasm default.
 * A non-nullable reference needs an explicit value before it can be read or imported.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class GlobalInstance(
    public val type: GlobalType,
    internal val typeContext: Module? = null,
) {
    internal var heapGuard: HeapGuard? = null
    private var stored: Value? =
        if ((type.type as? RefType)?.nullable == false) null else zeroOf(type.type, typeContext)
    private var initialized = false

    init {
        val heap = (type.type as? RefType)?.heap
        require(heap !is HeapType.Index || typeContext?.types?.getOrNull(heap.value) != null) {
            "a global with concrete type ${type.type} requires its defining module and type"
        }
    }

    internal val heapReference: Value.Ref? get() = stored as? Value.Ref

    public val value: Value
        get() = checkNotNull(stored) { "global ${type.type} has not been initialized" }.copyVector()

    public fun set(v: Value): Unit = set(v, null)

    internal fun set(v: Value, origin: GcOwner?) {
        require(type.mutability == Mutability.VAR) { "global is immutable" }
        assign(v, origin)
    }

    /** An immutable global can be initialized once, before an instance imports it. */
    public fun init(v: Value) {
        require(type.mutability == Mutability.VAR || !initialized) { "global is immutable" }
        assign(v)
    }

    private fun assign(v: Value, origin: GcOwner? = null) {
        require(accepts(v)) { "global expects ${type.type}, received ${v.describeType()}" }
        stored = v.copyVector()
        if (v is Value.Ref) heapGuard?.writtenBy(origin)
        initialized = true
    }

    internal fun accepts(v: Value): Boolean = v.matches(type.type, typeContext)

    internal fun checkImport(import: Import, expected: GlobalType, module: Module) {
        if (stored == null) {
            throw LinkException("uninitialized global of type ${type.type}", import.module, import.field)
        }
        val compatible = type.mutability == expected.mutability && if (expected.mutability == Mutability.VAR) {
            valueTypesEquivalent(module, expected.type, typeContext, type.type)
        } else {
            valueTypeSubtypeAcross(typeContext, type.type, module, expected.type)
        }
        if (!compatible) {
            throw LinkException(
                "incompatible import: expected global type $expected, found $type",
                import.module,
                import.field,
            )
        }
    }

    internal fun markImported() {
        initialized = true
    }

    /** The checked snapshot reader already detached vector bytes before host callbacks. */
    internal fun installSnapshotValue(value: Value) {
        stored = value
        if (value is Value.Ref) heapGuard?.valid = false
        initialized = true
    }
}

private fun initialByteSize(pages: ULong): Int {
    if (pages > (Int.MAX_VALUE / MemoryInstance.PAGE_SIZE).toULong()) {
        throw InstantiationFailure(
            "memory minimum $pages pages exceeds the contiguous backend limit; " +
                "this runtime backend supports at most ${Int.MAX_VALUE} contiguous bytes",
        )
    }
    return (pages * MemoryInstance.PAGE_SIZE.toULong()).toInt()
}

private fun checkedTableSize(elements: ULong): Int {
    if (elements > Int.MAX_VALUE.toULong()) {
        throw InstantiationFailure(
            "table minimum $elements exceeds this runtime backend's ${Int.MAX_VALUE}-element limit",
        )
    }
    return elements.toInt()
}

private fun initialNullReference(type: RefType, module: Module?): Value.Ref = when (type.heap) {
    HeapType.Func, HeapType.NoFunc -> Value.NULL_FUNC
    HeapType.Extern, HeapType.NoExtern -> Value.NULL_EXTERN
    HeapType.Exn, HeapType.NoExn -> Value.NULL_EXN
    is HeapType.Index ->
        when (module?.types?.getOrNull(type.heap.value)) {
            is FuncType -> Value.NULL_FUNC
            else -> Value.NULL_GC
        }
    else -> Value.NULL_GC
}
