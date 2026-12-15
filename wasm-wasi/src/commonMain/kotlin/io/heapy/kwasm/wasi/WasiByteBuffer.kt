package io.heapy.kwasm.wasi

/** Owns [initial] and exposes only the live prefix through copying reads. */
internal class WasiByteBuffer(
    initial: ByteArray = ByteArray(0),
    private val maxBytes: Int,
) {
    init {
        require(initial.size <= maxBytes) { "initial size exceeds the buffer limit" }
    }

    private var storage = initial
    var size: Int = initial.size
        private set

    fun bytes(): ByteArray = storage.copyOf(size)

    fun text(): String = storage.decodeToString(0, size, throwOnInvalidSequence = true)

    fun read(start: Int, count: Int): ByteArray = storage.copyOfRange(start, start + count)

    fun write(position: Int, bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        if (bytes.size > Int.MAX_VALUE - position) throw WasiFileSystemException(WasiErrno.FBIG)
        val end = position + bytes.size
        if (end > size) resize(end)
        bytes.copyInto(storage, position)
        return bytes.size
    }

    fun resize(length: Int) {
        if (length > maxBytes) throw WasiFileSystemException(WasiErrno.FBIG)
        if (length > storage.size) {
            // New arrays have zeroed tails, including any gap in a sparse write.
            val capacity = maxOf(64L, storage.size.toLong() * 2)
            val preferred = if (capacity > Int.MAX_VALUE) length else maxOf(length, capacity.toInt())
            storage = storage.copyOf(minOf(maxBytes, preferred))
        } else if (length < size) {
            if (length <= storage.size / 4) {
                storage = storage.copyOf(length)
            } else {
                // Growing again within this allocation must not expose old bytes.
                storage.fill(0, length, size)
            }
        }
        size = length
    }
}
