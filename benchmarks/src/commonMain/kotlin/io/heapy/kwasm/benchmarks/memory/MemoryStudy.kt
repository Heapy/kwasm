package io.heapy.kwasm.benchmarks.memory

import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import kotlin.time.measureTimedValue

internal expect class Mapping(bytes: Long) {
    fun load(address: Long): Int
    fun store(address: Long, value: Int)
    fun close()
}

private const val PAGES = 65_538L
private const val WIDTH = 512
private const val ROUNDS = 2_048

/** The prototype handles only aligned i32 access. Both paths check the guest bounds. */
private inline fun probe(addresses: LongArray, read: (Long) -> Int, write: (Long, Int) -> Unit): Long {
    var total = 0L
    repeat(ROUNDS) {
        for (address in addresses) {
            val value = read(address)
            write(address, value + 1)
            total += value
        }
    }
    return total
}

/** One backend per process. Report setup, first touch and one million read/modify/write pairs. */
public fun main(args: Array<String>) {
    val (backend, pattern) = args
    val scale = MemoryType.DEFAULT_PAGE_SIZE.toLong()
    val pages = if (pattern == "small") WIDTH.toLong() else PAGES
    val addresses = LongArray(WIDTH) { i ->
        when (pattern) {
            "small" -> i * scale
            "hot" -> (if (i % 2 == 0) 1L shl 31 else 1L shl 32) + 4 * i
            "scattered" -> (if (i % 2 == 0) 1L shl 31 else 1L shl 32) - (i / 2) * scale
            else -> error("unknown access pattern $pattern")
        }
    }
    val (storage, setup) = measureTimedValue {
        when (backend) {
            "portable" -> MemoryInstance(MemoryType(Limits(pages.toULong(), null, indexType = IndexType.I64)))
            "mapped" -> Mapping(pages * scale)
            else -> error("unknown backend $backend")
        }
    }
    try {
        val (_, touch) = measureTimedValue {
            for (p in addresses) {
                when (storage) {
                    is MemoryInstance -> { check(storage.loadI32(p) == 0); storage.storeI32(p, 1) }
                    is Mapping -> { check(storage.load(p) == 0); storage.store(p, 1) }
                }
            }
        }
        println("SETUP ns=${setup.inWholeNanoseconds} touch=${touch.inWholeNanoseconds}")
        repeat(13) { sample ->
            val (result, elapsed) = measureTimedValue {
                when (storage) {
                    is MemoryInstance -> probe(addresses, storage::loadI32, storage::storeI32)
                    is Mapping -> probe(addresses, storage::load, storage::store)
                    else -> error("unknown storage")
                }
            }
            val expected = WIDTH * ROUNDS.toLong() * (2L * sample * ROUNDS + ROUNDS + 1) / 2
            check(result == expected) { "wrong checksum $result at $sample" }
            if (sample >= 6) println("SAMPLE ns=${elapsed.inWholeNanoseconds} ops=${WIDTH * ROUNDS}")
        }
    } finally {
        if (storage is Mapping) storage.close()
    }
}
