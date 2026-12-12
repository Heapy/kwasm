package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class WatAddressWidthTest {
    // Section bytes from wasm-tools parse 1.264.0, checked with wasm-tools validate.
    private fun assertBinary(body: String, sections: String) {
        assertContentEquals(("0061736d01000000" + sections).hexToByteArray(), WatComposer.compose("(module $body)"))
    }

    @Test
    fun fullWidthLimitsOffsetsAndInlineSegments() {
        assertBinary(
            "(table i64 0 0xffff_ffff_ffff_ffff funcref)",
            "040e01700500ffffffffffffffffff01",
        )
        assertBinary(
            "(table i64 1 4 externref) (memory i64 0 0x1_0000_0000_0000)",
            "0405016f050104050a01050080808080808040",
        )
        assertBinary(
            "(memory i64 (data \"abc\"))",
            "0504010501010b09010042000b03616263",
        )
        assertBinary(
            "(memory i64 1) (func (result i32) i64.const 0 i32.load offset=0xffff_ffff_ffff_ffff)",
            "0105016000017f0302010005030104010a1201100042002802ffffffffffffffffff010b",
        )
        assertBinary(
            "(import \"s\" \"t\" (table i64 0 funcref)) (import \"s\" \"m\" (memory i64 0))",
            "02100201730174017004000173016d020400",
        )
        assertBinary(
            "(table i32 1 funcref) (memory i32 1)",
            "0404017000010503010001",
        )
        assertBinary(
            "(func) (table 0 funcref) (table i64 funcref (elem 0))",
            "0104016000000302010004080270000070050101090901020142000b0001000a040102000b",
        )
    }

    @Test
    fun widthIsAUniquePrefixAndNaturalsAreBounded() {
        for (body in listOf(
            "(table i32 i64 1 funcref)",
            "(table 0 i32)",
            "(table 1 funcref (elem))",
            "(memory 1 i64)",
            "(memory i64 i64 1)",
            "(memory i64 0 (data))",
            "(memory i64 0x1_0000_0000_0000_0000)",
            "(table i64 18446744073709551616 funcref)",
            "(func i32.load offset=0x1_0000_0000_0000_0000)",
            "(func i32.load offset=-1)",
            "(func i32.load align=0x8000_0000_0000_0000)",
        )) {
            assertFailsWith<WatException>(body) { WatComposer.compose("(module $body)") }
        }
    }
}
