package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WatLiteralTest {
    @Test
    fun stringsKeepByteEscapesSeparateFromUtf8Text() {
        val fields = WatLexer("""("é" "\c3\a9" "\u{e9}" "\u{1_f642}")""").tokens
        val node = SexprReader(fields).readAll().single() as Sexpr.Node
        assertEquals(listOf("é", "é", "é", "🙂"), node.items.map { (it as Sexpr.Str).value })

        // wat2wasm emits UTF-8 for ordinary characters and a single byte for each hex escape.
        val bytes = WatComposer.compose(
            """
            (module (memory 1)
              (export "\c3\a9" (memory 0))
              (data (i32.const 0) "é\ff\AF" "\01" "\u{20ac}"))
            """.trimIndent(),
        )
        assertContentEquals("0061736d01000000050301000107060102c3a902000b0e010041000b08c3a9ffaf01e282ac".hexToByteArray(), bytes)
    }

    @Test
    fun rejectsMalformedTokensAndUnterminatedComments() {
        for (invalid in listOf(
            "(; outer (; nested ;)", "\"open", "\"bad\\q\"", "\"\\0x\"",
            "\"\\u{}\"", "\"\\u{d800}\"", "\"\\u{110000}\"", "\"a\nb\"",
        )) {
            assertFailsWith<WatException>(invalid) { WatLexer(invalid) }
        }
        assertFailsWith<WatException> { WatLexer(";)") }
        assertFailsWith<WatException> { WatComposer.compose("""(module (func (export "\ff")))""") }
    }

    @Test
    fun growsAcrossLebBoundariesWithoutSharingBuffers() {
        val data = ByteArray(16_384) { it.toByte() }
        val writer = BinaryWriter().writeSection(11) { writeBytes(data) }
        data.fill(0)
        val output = writer.toByteArray()
        assertContentEquals(byteArrayOf(11, -128, -128, 1), output.copyOfRange(0, 4))
        assertEquals(16_388, writer.size())
        output.fill(0)
        assertContentEquals(ByteArray(16_384) { it.toByte() }, writer.toByteArray().copyOfRange(4, writer.size()))
    }

    @Test
    fun preservesAllIntegerBitsAndExactSignedNaNPayloads() {
        val bytes = WatComposer.compose(
            """
            (module (func (result i64) i64.const 0xffff_ffff_ffff_ffff)
                    (func (result f32) f32.const -nan:0x1234)
                    (func (result f64) f64.const +nan:0x1234))
            """.trimIndent(),
        )
        val expected = "0061736d01000000010d036000017e6000017d6000017c030403000102" +
            "0a1a030400427f0b070043341280ff0b0b0044341200000000f07f0b"
        assertContentEquals(expected.hexToByteArray(), bytes)
        assertEquals(Long.MIN_VALUE, integerBits("-0x8000000000000000", 64))
        assertEquals(4294967295L, integerBits("4_294_967_295", 32))
        for (literal in listOf("0x100000000", "-2147483649", "_1", "1__0", "0x_1")) {
            assertFailsWith<WatException>(literal) { integerBits(literal, 32) }
        }
        for (literal in listOf("nan:0x0", "nan:0x800000", "infX", "0x1p128", "1e90", "0x1p+")) {
            assertFailsWith<WatException>(literal) { floatBits(literal, 32) }
        }
    }

    @Test
    fun hexFloatsRoundTiesToEvenAtTheRequestedPrecision() {
        assertEquals(0x80000000L, floatBits("-0x0p0", 32))
        assertEquals(0x3f800000L, floatBits("0x1.000001p0", 32))
        assertEquals(0x3f800001L, floatBits("0x1.0000010000000001p0", 32))
        assertEquals(0x40000000L, floatBits("0x1.ffffffp0", 32))
        assertEquals(0L, floatBits("0x1p-150", 32))
        assertEquals(2L, floatBits("0x3p-150", 32))
        assertEquals(1L, floatBits("0x1p-1074", 64))
        assertEquals(0x7fefffffffffffffL, floatBits("0x1.fffffffffffffp1023", 64))
    }
}
