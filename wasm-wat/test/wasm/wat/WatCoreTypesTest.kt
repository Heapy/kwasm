package io.heapy.kwasm.wat

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class WatCoreTypesTest {
    // Reference sections from wasm-tools parse 1.264.0, checked with wasm-tools validate.
    private fun assertBinary(body: String, sections: String) {
        assertContentEquals(("0061736d01000000" + sections).hexToByteArray(), WatComposer.compose("(module $body)"))
    }

    @Test
    fun recursiveDeclarationsEncodeTheirGroupsAndKeepImplicitTypesIndependent() {
        assertBinary(
            "(rec) (rec (type (func (param (ref null 1)))) (type (struct (field (mut i8)) (field (ref null 0)))))",
            "0111024e004e0260016301005f027801630000",
        )
        assertBinary(
            "(type (sub (struct (field i16)))) (type (sub final 0 (struct (field i16) (field i32)))) (type (array (mut i8)))",
            "01130350005f0177004f01005f0277007f005e7801",
        )
        assertBinary(
            "(rec (type (func)) (type (func))) (func)",
            "010c024e02600000600000600000030201020a040102000b",
        )
    }

    @Test
    fun catchLabelsReferToTheEnclosingBlock() {
        val ordinary = "010401600000030201000d030100000a1201100002401f4002000000020008000b0b0b"
        assertBinary("(tag) (func block try_table (catch 0 0) (catch_all 0) throw 0 end end)", ordinary)
        assertBinary(
            "(tag) (func (block \$exit (try_table (catch 0 \$exit) (catch_all \$exit) (throw 0))))",
            ordinary,
        )
        assertBinary(
            "(tag) (func (block (result exnref) (try_table (catch_ref 0 0) (catch_all_ref 0) (throw 0)) unreachable) throw_ref)",
            "010401600000030201000d030100000a1401120002691f4002010000030008000b000b0a0b",
        )
    }

    @Test
    fun malformedTypesAndControlClausesAreRejected() {
        for (body in listOf(
            "(rec (func))",
            "(type (sub))",
            "(type (array i32 i32))",
            "(func block else end)",
            "(func if else else end)",
            "(func (try_table (catch 0)))",
            "(func try_table (catch_all 0 1) end)",
            "(func (try_table \$inner (catch_all \$inner)))",
        )) {
            assertFailsWith<WatException>(body) { WatComposer.compose("(module $body)") }
        }
    }
}
