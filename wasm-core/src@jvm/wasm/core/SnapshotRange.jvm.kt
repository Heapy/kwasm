package io.heapy.kwasm

import java.util.Arrays

internal actual fun snapshotRangeMatches(input: ByteArray, start: Int, expected: ByteArray): Boolean =
    Arrays.equals(input, start, start + expected.size, expected, 0, expected.size)
