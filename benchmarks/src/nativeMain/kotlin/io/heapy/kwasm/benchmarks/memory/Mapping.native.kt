@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.benchmarks.memory

import kotlinx.cinterop.IntVar
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import platform.posix.MAP_ANON
import platform.posix.MAP_FAILED
import platform.posix.MAP_PRIVATE
import platform.posix.PROT_READ
import platform.posix.PROT_WRITE
import platform.posix.mmap
import platform.posix.munmap

internal actual class Mapping actual constructor(private val bytes: Long) {
    private val base = checkNotNull(
        mmap(null, bytes.convert(), PROT_READ or PROT_WRITE, MAP_PRIVATE or MAP_ANON, -1, 0)
    ).also { check(it != MAP_FAILED) }.reinterpret<IntVar>()

    actual fun load(address: Long): Int {
        require(address >= 0 && address <= bytes - 4)
        return base[address ushr 2]
    }

    actual fun store(address: Long, value: Int) {
        require(address >= 0 && address <= bytes - 4)
        base[address ushr 2] = value
    }

    actual fun close() {
        check(munmap(base, bytes.convert()) == 0)
    }
}
