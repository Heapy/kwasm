package io.heapy.kwasm.benchmarks.memory

import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

internal actual class Mapping actual constructor(private val bytes: Long) {
    private val chunk = 1L shl 30
    private val path = Files.createTempFile("kwasm-memory-", ".bin")
    private val buffers = FileChannel.open(
        path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE,
    ).use { file ->
        Array(((bytes + chunk - 1) / chunk).toInt()) { index ->
            val start = index * chunk
            file.map(FileChannel.MapMode.READ_WRITE, start, minOf(chunk, bytes - start)).order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    actual fun load(address: Long): Int {
        require(address >= 0 && address <= bytes - 4)
        return buffers[(address ushr 30).toInt()].getInt((address and (chunk - 1)).toInt())
    }

    actual fun store(address: Long, value: Int) {
        require(address >= 0 && address <= bytes - 4)
        buffers[(address ushr 30).toInt()].putInt((address and (chunk - 1)).toInt(), value)
    }

    actual fun close() = Unit // MappedByteBuffers are reclaimed when the single-fork process exits.
}
