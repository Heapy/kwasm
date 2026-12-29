package io.heapy.kwasm

import io.heapy.kwasm.ir.halfBits
import io.heapy.kwasm.ir.halfFloat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class HalfPrecisionTest {
    @Test
    fun everyEncodingAndBothSidesOfEveryFiniteMidpoint() {
        var finite = 0
        for (raw in 0..65535) {
            val exponent = (raw ushr 10) and 31
            val fraction = raw and 1023
            val actual = halfFloat(raw)
            if (exponent == 31) {
                if (fraction == 0) {
                    assertEquals(if (raw < 32768) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY, actual)
                    assertEquals(raw, halfBits(actual.toDouble()))
                } else {
                    assertEquals(0x7fc00000, actual.toRawBits())
                    assertEquals(0x7e00, halfBits(actual.toDouble()))
                }
                continue
            }
            finite++
            val unit = Float.fromBits((127 + maxOf(1, exponent) - 25) shl 23)
            val step = if (raw < 32768) unit else -unit
            val expected = step * (if (exponent == 0) fraction else fraction + 1024)
            if (actual.toRawBits() != expected.toRawBits()) fail("expand $raw -> $actual, expected $expected")
            if (halfBits(actual.toDouble()) != raw) fail("round trip $raw")
            val mid = expected + step.toDouble() / 2
            val nearest = raw + (raw and 1)
            if (halfBits(mid) != nearest || halfBits(mid.toFloat().toDouble()) != nearest ||
                halfBits(Double.fromBits(mid.toRawBits() - 1)) != raw ||
                halfBits(Double.fromBits(mid.toRawBits() + 1)) != raw + 1
            ) fail("rounding at $mid adjacent to $raw")
        }
        assertEquals(63_488, finite)
    }
}
