package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WatEncodingTest {
    // Golden sections were generated independently with wat2wasm 1.0.42.
    private fun assertBinary(body: String, vararg sections: String) {
        val hex = "0061736d01000000" + sections.joinToString("")
        assertContentEquals(hex.hexToByteArray(), WatComposer.compose("(module $body)"))
    }

    @Test
    fun evaluatesFoldedOperandsLeftToRight() {
        assertBinary(
            """(func (export "run") (result i32) (i32.sub (i32.const 50) (i32.mul (i32.const 4) (i32.const 2))))""",
            "0105016000017f", "03020100", "0707010372756e0000", "0a0c010a004132410441026c6b0b",
        )
        assertBinary(
            "(func (result i32) (i32.popcnt (i32.clz (i32.ctz (i32.const 4)))))",
            "0105016000017f", "03020100", "0a0901070041046867690b",
        )
    }

    @Test
    fun branchTableStopsBeforeTheNextInstructionAndConsumesRepeatedLabels() {
        assertBinary(
            $$"""
            (func (param i32)
              block $done
                block $inner local.get 0 br_table $inner $done end $inner
                nop
              end $done)
            """,
            "01050160017f00", "03020100", "0a11010f000240024020000e0100010b010b0b",
        )
    }

    @Test
    fun blockAndIndirectCallSignaturesAreInTheTypeSection() {
        assertBinary(
            "(func (result i32 i64) block (result i32 i64) i32.const 1 i64.const 2 end)",
            "0106016000027f7e", "03020100", "0a0b0109000200410142020b0b",
        )
        assertBinary(
            $$"""
            (table 1 funcref) (table $t 1 funcref)
            (func (result i32) (call_indirect $t (param i32) (result i32) (i32.const 5) (i32.const 0)))
            """,
            "010a026000017f60017f017f", "03020100", "040702700001700001", "0a0b010900410541001101010b",
        )
    }

    @Test
    fun encodesAllEightElementSegmentForms() {
        assertBinary(
            $$"""
            (func $f) (table $t 2 funcref) (table $u 2 funcref)
            (elem $a (i32.const 0) func $f $f)
            (elem $b func $f)
            (elem $c (table $u) (offset i32.const 1) func $f)
            (elem $d declare func $f)
            (elem (i32.const 0) funcref (ref.null func))
            (elem funcref (ref.null func))
            (elem (table $u) (i32.const 0) funcref (item ref.null func))
            (elem declare funcref (ref.null func))
            """,
            "010401600000", "03020100", "040702700002700002",
            "093608" +
                "0041000b020000" + "01000100" + "020141010b000100" + "03000100" +
                "0441000b01d0700b" + "057001d0700b" + "060141000b7001d0700b" + "077001d0700b",
            "0a040102000b",
        )
    }

    @Test
    fun encodesExplicitAndNaturalAlignmentForANonzeroMemory() {
        assertBinary(
            $$"""
            (memory 1) (memory $y 1)
            (func (result i64)
              i32.const 0 i64.const 2 i64.store $y offset=0x1_0 align=4
              i32.const 0 i64.load $y offset=16)
            """,
            "0105016000017e", "03020100", "05050200010001", "0a1201100041004202374201104100294301100b",
        )
    }

    @Test
    fun encodesTypedSelectAndSaturatingConversion() {
        assertBinary(
            "(func (param i32) (result externref) (select (result externref) (ref.null extern) (ref.null extern) (local.get 0)))",
            "01060160017f016f", "03020100", "0a0d010b00d06fd06f20001c016f0b",
        )
        assertBinary(
            "(func (result i32) (i32.trunc_sat_f32_u (f32.const inf)))",
            "0105016000017f", "03020100", "0a0b010900430000807ffc010b",
        )
    }

    @Test
    fun rejectsInvalidAndAmbiguousReferences() {
        for (fields in listOf(
            $$"""(func $f) (func $f)""",
            $$"""(func (param $v i32) (local $v i64))""",
            $$"""(func memory.copy 0 $missing)""",
            $$"""(func table.copy $missing 0)""",
            $$"""(func block $a end $b)""",
            $$"""(type $t (func (param i32))) (func (type $t) (param i64))""",
            "(func i32.load align=3)", "(func i32.store align=0)", "(func br_table)",
            "(func local.get 4294967296)", "(func call -1)", "(func (i32.const))",
            "(func (type))", "(start)", "(func (export))", "(global (mut))",
            "(elem (table))", "(data (memory))", "(export \"x\" (func))",
            "(func $)", "(func $\"\")",
        )) {
            assertFailsWith<WatException>(fields) { WatComposer.compose("(module $fields)") }
        }
    }

    @Test
    fun escapedIdentifiersUseTheSameNameAsPlainIdentifiers() {
        val named = WatComposer.compose(
            $$"""
            (module $"module name"
              (func $"\41B")
              (func (call $AB) (call $"A\42") block $"done" br $done end $"done"))
            """,
        )
        val numeric = WatComposer.compose("(module (func) (func call 0 call 0 block br 0 end))")
        assertContentEquals(numeric, named)
    }

    @Test
    fun aComposerInstanceCanBeUsedRepeatedly() {
        val items = SexprReader(WatLexer($$"""(func $f) (start $f)""").tokens).readAll()
        val composer = WatComposer(Sexpr.Node(0, items))
        val expected = composer.compose()
        assertContentEquals(expected, composer.compose())
        assertEquals(2, items.size)
    }
}
