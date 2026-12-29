package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WatHalfPrecisionTest {
    @Test
    fun halfLiteralsRoundAtTheLanePrecision() {
        for ((text, expected) in listOf(
            "1.00048828125" to 0x3c00,
            "1.0004882812500000000000001" to 0x3c01,
            "1.0014648437499999999999999" to 0x3c01,
            "1.00146484375" to 0x3c02,
            "0x1.0020000000000001p0" to 0x3c01,
            "-0x1p-25" to 0x8000,
            "2.98023223876953125e-8" to 0,
            "2.98023223876953125000000001e-8" to 1,
            "0.0000610053539276123046875" to 0x400,
            "65519.99999999999999999999999" to 0x7bff,
            "-nan:0x3ff" to 0xffff,
        )) assertEquals(expected.toLong(), floatBits(text, 16), text)
        for (invalid in listOf("65520", "-0x1.ffep15", "nan:0x400", "nan:0x0", "0e", "0e-", "1.0.0")) {
            assertFailsWith<WatException>(invalid) { floatBits(invalid, 16) }
        }
        val halves = "f16x8 1 -0x1p-24 -0 nan nan:0x1 -inf 0x1.ffcp15 -0.5"
        val words = "i16x8 0x3c00 0x8001 0x8000 0x7e00 0x7c01 0xfc00 0x7bff 0xb800"
        val text = "(module (func (result v128) v128.const @) (data (v128 @)))"
        assertContentEquals(
            WatComposer.compose(text.replace("@", words), numericData = true),
            WatComposer.compose(text.replace("@", halves), numericData = true),
        )
    }
}
