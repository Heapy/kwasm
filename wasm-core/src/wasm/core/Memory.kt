package io.heapy.kwasm

import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.MemoryType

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

private fun initialByteSize(pages: ULong): Int {
    if (pages > (Int.MAX_VALUE / MemoryInstance.PAGE_SIZE).toULong()) {
        throw InstantiationFailure(
            "memory minimum $pages pages exceeds the contiguous backend limit; " +
                "this runtime backend supports at most ${Int.MAX_VALUE} contiguous bytes",
        )
    }
    return (pages * MemoryInstance.PAGE_SIZE.toULong()).toInt()
}
