package io.heapy.kwasm

import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.MemoryType

/** Little-endian linear memory. Bounds are in bytes, growth counts guest pages. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class MemoryInstance(initial: MemoryType) {
    internal var budget: StorageBudget? = null
    private val minimumPages: ULong = initial.limits.min
    public val shared: Boolean = initial.limits.shared
    public val indexType: IndexType = initial.limits.indexType
    public val pageSize: Int = initial.pageSize.toInt()
    private val pageShift = pageSize.countTrailingZeroBits()
    public val sizeInPages: ULong get() = (byteSize ushr pageShift).toULong()
    public val maxPages: ULong? = initial.limits.max
    private val pageLimit = minOf(
        initial.maxPageCount, maxPages ?: ULong.MAX_VALUE, Long.MAX_VALUE.toULong() shr pageShift,
    ).toLong()

    /** Logical size. Growth, quotas and bounds checks never use the backing capacity. */
    public var byteSize: Long = 0
        private set
    private var bytes: ByteArray
    private var pages: PagedMemory? = null
    internal val contiguous: Boolean get() = pages == null
    internal val capacityBytes: Long get() = pages?.capacity?.times(STORAGE_BLOCK_BYTES) ?: bytes.size.toLong()
    internal val buffer: ByteArray get() = bytes

    init {
        if (shared && maxPages == null) throw InstantiationFailure("shared memory requires a maximum")
        if (minimumPages > pageLimit.toULong()) {
            throw InstantiationFailure("memory minimum $minimumPages pages exceeds the backend limit of $pageLimit")
        }
        byteSize = minimumPages.toLong() shl pageShift
        if (byteSize > MAX_CONTIGUOUS_BYTES) {
            pages = PagedMemory()
            bytes = EMPTY
        } else {
            bytes = allocate(byteSize.toInt())
                ?: throw InstantiationFailure("memory minimum $minimumPages pages cannot be allocated by this backend")
        }
    }

    /**
     * Borrow the live range of a contiguous memory, trimming spare capacity if necessary.
     * Successful nonzero growth or restore invalidates the borrow. Use [loadInto] and [store]
     * for larger memories or across a suspension point.
     */
    public fun borrowBytes(): ByteArray {
        check(contiguous) { "memory exceeds $MAX_CONTIGUOUS_BYTES contiguous bytes, use loadInto or store" }
        if (bytes.size.toLong() != byteSize) replaceBuffer(bytes.copyOf(byteSize.toInt()), byteSize)
        return bytes
    }

    /** Return the old page count, or -1 without mutation if the request cannot be met. */
    public fun grow(delta: Long): Long {
        val old = byteSize ushr pageShift
        if (delta == 0L) return old
        val available = (budget?.availableMemoryBytes() ?: Long.MAX_VALUE) ushr pageShift
        if (delta < 0 || delta > pageLimit - old || delta > available) return -1
        val required = old + delta
        val newSize = required shl pageShift
        if (pages != null) {
            budget?.resizeMemory(newSize - byteSize, 0)
            byteSize = newSize
        } else if (newSize > MAX_CONTIGUOUS_BYTES) {
            // Finish constructing the sparse image before detaching a host borrow.
            val next = try {
                PagedMemory().also { it.importBytes(bytes, byteSize.toInt()) }
            } catch (_: OutOfMemoryError) {
                return -1
            }
            replaceBuffer(EMPTY, newSize, next)
        } else if (newSize <= bytes.size) {
            bytes.fill(0, byteSize.toInt(), newSize.toInt())
            replaceBuffer(bytes, newSize)
        } else {
            val ceiling = minOf(MAX_CONTIGUOUS_BYTES.toLong() ushr pageShift, old + minOf(available, pageLimit - old))
            val capacity = bytes.size.toLong() ushr pageShift
            val preferred = minOf(ceiling, maxOf(required, capacity + capacity / 2))
            val replacement = allocate((preferred shl pageShift).toInt())
                ?: (if (preferred > required) allocate(newSize.toInt()) else null)
                ?: return -1
            bytes.copyInto(replacement, endIndex = byteSize.toInt())
            replaceBuffer(replacement, newSize)
        }
        return old
    }

    private fun allocate(count: Int): ByteArray? = try {
        ByteArray(count)
    } catch (_: OutOfMemoryError) {
        null
    }

    private fun replaceBuffer(replacement: ByteArray, newSize: Long, sparse: PagedMemory? = null) {
        val newCapacity = sparse?.capacity?.times(STORAGE_BLOCK_BYTES) ?: replacement.size.toLong()
        budget?.resizeMemory(newSize - byteSize, newCapacity - capacityBytes)
        bytes = replacement
        pages = sparse
        byteSize = newSize
    }

    private inline fun modify(storage: PagedMemory, operation: (PagedMemory) -> Unit) {
        val before = storage.capacity
        operation(storage)
        val change = storage.capacity - before
        if (change != 0L) budget?.resizeMemory(0, change * STORAGE_BLOCK_BYTES)
    }

    public fun checkRange(addr: Long, len: Int) {
        if (len < 0 || addr < 0 || addr > byteSize - len) throw ExecutionTrap.oobMemory(addr, len)
    }

    public fun checkRange(addr: Long, len: Long) {
        if (len < 0 || addr < 0 || addr > byteSize - len) throw ExecutionTrap.oobMemory(addr, len)
    }

    public fun load(addr: Long, len: Int): ByteArray {
        checkRange(addr, len)
        val storage = pages ?: return bytes.copyOfRange(addr.toInt(), addr.toInt() + len)
        return ByteArray(len).also { storage.loadInto(addr, it, 0, len) }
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
        val storage = pages
        if (storage == null) bytes.copyInto(destination, destinationOffset, addr.toInt(), addr.toInt() + length)
        else storage.loadInto(addr, destination, destinationOffset, length)
    }

    public fun store(
        addr: Long,
        data: ByteArray,
        sourceOffset: Int = 0,
        length: Int = data.size - sourceOffset,
    ) {
        require(sourceOffset in 0..data.size && length in 0..data.size - sourceOffset)
        checkRange(addr, length)
        val storage = pages
        if (storage == null) data.copyInto(bytes, addr.toInt(), sourceOffset, sourceOffset + length)
        else modify(storage) { it.store(addr, data, sourceOffset, length) }
    }

    /** Internal codecs may read only [len] bytes at the supplied offset during this call. */
    @InternalKwasmApi
    public fun <T> readRegion(addr: Long, len: Int, read: (ByteArray, Int, Int) -> T): T {
        checkRange(addr, len)
        return if (contiguous) read(bytes, addr.toInt(), len) else read(load(addr, len), 0, len)
    }

    public fun fill(addr: Long, length: Long, value: Byte) {
        checkRange(addr, length)
        if (length == 0L) return
        val storage = pages
        if (storage == null) bytes.fill(value, addr.toInt(), (addr + length).toInt())
        else modify(storage) { it.fill(addr, length, value) }
    }

    /** Both ranges must fit before the first write. Overlapping aliases follow memmove order. */
    public fun copyFrom(source: MemoryInstance, src: Long, dst: Long, count: Long) {
        source.checkRange(src, count)
        checkRange(dst, count)
        if (count == 0L || this === source && src == dst) return
        val input = source.pages
        when {
            input == null -> store(dst, source.bytes, src.toInt(), count.toInt())
            contiguous -> input.loadInto(src, bytes, dst.toInt(), count.toInt())
            else -> input.copyTo(this, src, dst, count, this === source && src < dst && dst - src < count)
        }
    }

    public fun loadByte(addr: Long): Int {
        checkRange(addr, 1)
        return pages?.loadByte(addr) ?: (bytes[addr.toInt()].toInt() and 255)
    }

    public fun loadU16(addr: Long): Int {
        checkRange(addr, 2)
        return pages?.load(addr, 2)?.toInt() ?: bytes.readHalfWord(addr.toInt())
    }

    public fun loadI32(addr: Long): Int {
        checkRange(addr, 4)
        return pages?.load(addr, 4)?.toInt() ?: bytes.readWord(addr.toInt())
    }

    public fun loadI64(addr: Long): Long {
        checkRange(addr, 8)
        return pages?.load(addr, 8) ?: bytes.readDoubleWord(addr.toInt())
    }

    public fun storeByte(addr: Long, v: Int) {
        checkRange(addr, 1)
        val storage = pages
        if (storage == null) bytes[addr.toInt()] = v.toByte()
        else modify(storage) { it.store(addr, 1, v.toLong()) }
    }

    public fun storeI16(addr: Long, v: Int) {
        checkRange(addr, 2)
        val storage = pages
        if (storage == null) bytes.writeHalfWord(addr.toInt(), v)
        else modify(storage) { it.store(addr, 2, v.toLong()) }
    }

    public fun storeI32(addr: Long, v: Int) {
        checkRange(addr, 4)
        val storage = pages
        if (storage == null) bytes.writeWord(addr.toInt(), v)
        else modify(storage) { it.store(addr, 4, v.toLong()) }
    }

    public fun storeI64(addr: Long, v: Long) {
        checkRange(addr, 8)
        val storage = pages
        if (storage == null) bytes.writeDoubleWord(addr.toInt(), v)
        else modify(storage) { it.store(addr, 8, v) }
    }

    @InternalKwasmApi
    public fun snapshotMemory(): RuntimeMemorySnapshot =
        pages?.snapshot(byteSize) ?: RuntimeMemorySnapshot(bytes, 0, byteSize.toInt())

    internal fun validateSnapshotMemory(snapshot: RuntimeMemorySnapshot) {
        val size = snapshot.byteSize
        if (size % pageSize != 0L) {
            throw SnapshotStateException("memory byte length $size is not a multiple of the $pageSize-byte page size")
        }
        val count = size ushr pageShift
        if (count < minimumPages.toLong() || count > pageLimit) {
            throw SnapshotStateException("memory snapshot has $count pages, permitted range is $minimumPages..$pageLimit")
        }
    }

    internal fun prepareSnapshotBytes(snapshot: RuntimeMemorySnapshot, freshInstance: Boolean): PreparedStorage {
        val runs = snapshot.runs
        if (runs != null || snapshot.byteSize > MAX_CONTIGUOUS_BYTES) {
            val replacement = PagedMemory()
            if (runs != null) replacement.restore(runs)
            else replacement.importBytes(snapshot.bytes(), snapshot.size)
            return PreparedStorage { replaceBuffer(EMPTY, snapshot.byteSize, replacement) }
        }
        val replacement = if (freshInstance && bytes.size == snapshot.size) {
            bytes.also { snapshot.copyInto(it, 0) }
        } else snapshot.bytes()
        return PreparedStorage { replaceBuffer(replacement, snapshot.byteSize) }
    }

    public companion object {
        public const val MAX_CONTIGUOUS_BYTES: Int = 256 * 1024 * 1024
        /** Sparse storage and wire block. Independent of a guest's page size. */
        @InternalKwasmApi
        public const val STORAGE_BLOCK_BYTES: Int = 65_536
        private val EMPTY = ByteArray(0)
    }
}
