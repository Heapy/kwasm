package io.heapy.kwasm

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.memcmp

@OptIn(ExperimentalForeignApi::class)
internal actual fun snapshotRangeMatches(input: ByteArray, start: Int, expected: ByteArray): Boolean {
    require(start >= 0 && start <= input.size - expected.size)
    if (expected.isEmpty()) return true
    return input.usePinned { bytes ->
        expected.usePinned { original ->
            memcmp(bytes.addressOf(start), original.addressOf(0), expected.size.convert()) == 0
        }
    }
}
