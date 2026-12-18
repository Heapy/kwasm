package io.heapy.kwasm

import java.nio.ByteBuffer

internal actual fun snapshotRangeMatches(input: ByteArray, start: Int, expected: ByteArray): Boolean =
    ByteBuffer.wrap(input, start, expected.size) == ByteBuffer.wrap(expected)
