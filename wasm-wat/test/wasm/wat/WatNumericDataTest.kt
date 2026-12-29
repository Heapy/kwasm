package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class WatNumericDataTest {
    @Test
    fun signedLimitsPayloadsAndMixedShapesMatchWasmTools() {
        // wasm-tools 1.264.0 parse. Its passive form needs a leading empty string.
        checkEncoding(
            """
            (data (i8 -128 +255 0x7f) "\00é" (i16 -32_768 0xcafe) (i32 -2147483648 +0xffffffff)
                  (i64 0xffff_ffff_ffff_ffff -0x8000000000000000) (f32 -0.0 0x1p-149 nan:0x42)
                  (f64 -inf +0x1p-1074 -nan:0x42) (i8) (v128))
            """.trimIndent(),
            "0061736d010000000b4901014680ff7f00c3a90080feca00000080ffffffffffffffffffffffff" +
                "000000000000008000000080010000004200807f000000000000f0ff0100000000000000420000" +
                "000000f0ff",
        )
        checkEncoding(
            """
            (memory 1) (data (i32.const 5) (i16 0x07ff) "!" (f32 1.5) (f64 -0.0))
            """.trimIndent(),
            "0061736d0100000005030100010b15010041050b0fff07210000c03f0000000000000080",
        )
        checkEncoding(
            """
            (memory (data (v128 i32x4 0 1 2 -3 f64x2 1.0 0.5) (i8 255)))
            """.trimIndent(),
            "0061736d010000000504010101010b27010041000b21000000000100000002000000fdffffff00" +
                "0000000000f03f000000000000e03fff",
        )
        checkEncoding(
            """
            (memory i64 (data (v128 i8x16 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16
                            i16x8 -1 -2 -3 -4 5 6 7 8 i64x2 -1 +2 f32x4 -0 -1.5 -inf nan:0x42)))
            """.trimIndent(),
            "0061736d010000000504010501010b46010042000b400102030405060708090a0b0c0d0e0f10ff" +
                "fffefffdfffcff0500060007000800ffffffffffffffff0200000000000000000000800000c0bf" +
                "000080ff4200807f",
        )
        checkEncoding(
            """
            (memory (pagesize 1) (data (i32 0xcafef00d)))
            """.trimIndent(),
            "0061736d01000000050501090404000b0a010041000b040df0feca",
        )
    }

    private fun checkEncoding(fields: String, hex: String) {
        val text = "(module $fields)"
        assertFailsWith<WatException>(fields) { WatComposer.compose(text) }
        assertContentEquals(hex.hexToByteArray(), WatComposer.compose(text, numericData = true))
    }

    @Test
    fun numericAndStringFormsAgreeAcrossPageBoundariesAndOffsets() {
        val text = """(i32 0x44332211) "ABC" (i8 -1)"""
        for (fields in listOf(
            "(data @)", "(data \"\" @)", "(memory 1) (data (offset (i32.const 5)) @)",
            "(memory 1) (data (memory 0) (i32.const 0) @)",
            "(memory (data @))", "(memory (data \"${"x".repeat(65_532)}\" @))",
        )) {
            val strings = fields.replace("@", """"\11\22\33\44ABC\ff"""")
            assertContentEquals(WatComposer.compose(strings), WatComposer.compose(fields.replace("@", text), true))
        }
    }

    @Test
    fun aMemoryIndexStillRequiresAnOffsetAndEveryListMustBeComplete() {
        for (data in listOf(
            "(memory 0) (i8 1)", "(i8 256)", "(i8 -129)", "(i16 65536)", "(i16 -32769)",
            "(i32 0x1_0000_0000)", "(i64 -0x8000000000000001)", "(i16 0_)", "(i7 1)",
            "(f32 nan:0x0)", "(f64 nan:0x10000000000000)", "(i32 \"1\")", "(i16 (i16 1))",
            "(v128 i32x4 0 1 2)", "(v128 i64x2 0 1 2)", "(v128 i16x4)", "(v128 i32x4 0 1 2 3 f64x2)",
        )) {
            assertFailsWith<WatException>(data) { WatComposer.compose("(module (data $data))", numericData = true) }
        }
    }
}
