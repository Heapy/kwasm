package io.heapy.kwasm.tck

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** Each witness selects R = 0 among the alternatives permitted by the core profile. */
class RelaxedSimdTest {
    private fun words(word: String) = "i32x4 $word $word $word $word"

    private val zeros = words("0")
    private val negativeZero = words("0x80000000")
    private val plus32 = words("0x3f800001")
    private val minus32 = words("0x3f7ffffe")
    private val plus64 = "i64x2 0x3ff0000000000001 0x3ff0000000000001"
    private val minus64 = "i64x2 0x3feffffffffffffe 0x3feffffffffffffe"

    @Test
    fun deterministicChoices(): Unit = runBlocking {
        val coverage = OpcodeCoverage()
        for (mode in CorpusMode.entries) checkChoices(mode.store(coverage))
        coverage.report("supplemental")
    }

    private suspend fun checkChoices(store: Store) {
        val checked = mutableSetOf<Int>()
        suspend fun witness(code: Int, expected: String, vararg inputs: String) {
            val op = checkNotNull(SimdOperator.fromCode(code))
            val params = inputs.joinToString(" ") { "v128.const $it" }
            val wat = "(module (func (export \"run\") (result v128 v128) $params $op v128.const $expected))"
            val guest = Instance(store, Module.decode(WatComposer.compose(wat)), ResolvedImports())
            val (actual, reference) = guest.invoke("run")
            assertContentEquals((reference as Value.V128).bytes, (actual as Value.V128).bytes, op.mnemonic)
            checked.add(code)
        }
        try {
            witness(0x100, zeros, words("-1"), words("0x807f101f"))
            val f32 = "f32x4 nan inf -inf -1.5"
            val f64 = "f64x2 nan inf"
            witness(0x101, "i32x4 0 0x7fffffff 0x80000000 -1", f32)
            witness(0x102, "i32x4 0 -1 0 0", f32)
            witness(0x103, "i32x4 0 0x7fffffff 0 0", f64)
            witness(0x104, "i32x4 0 -1 0 0", f64)
            val bounds = "f32x4 2147483648 4294967296 -2147483648 -0"
            witness(0x101, "i32x4 0x7fffffff 0x7fffffff 0x80000000 0", bounds)
            witness(0x102, "i32x4 0x80000000 -1 0 0", bounds)
            witness(0x103, "i32x4 0x80000000 -1 0 0", "f64x2 -inf -1.75")
            witness(0x104, "i32x4 0 -1 0 0", "f64x2 -inf 4294967295.75")
            witness(0x105, zeros, plus32, minus32, "f32x4 -1 -1 -1 -1")
            witness(0x106, zeros, plus32, minus32, "f32x4 1 1 1 1")
            witness(0x107, zeros, plus64, minus64, "f64x2 -1 -1")
            witness(0x108, zeros, plus64, minus64, "f64x2 1 1")
            val mixed = words("0x81025304")
            for (code in 0x109..0x10c) witness(code, mixed, words("-1"), zeros, mixed)
            witness(0x10d, negativeZero, zeros, negativeZero)
            witness(0x10e, zeros, negativeZero, zeros)
            witness(0x10f, "f64x2 -0 -0", zeros, "f64x2 -0 -0")
            witness(0x110, zeros, "f64x2 -0 -0", zeros)
            val shorts = words("0x80008000")
            witness(0x111, words("0x7fff7fff"), shorts, shorts)
            val bytes = words("0x80808080")
            witness(0x112, words("0x01000100"), words("-1"), bytes)
            witness(0x112, shorts, bytes, bytes)
            witness(0x113, words("-65537"), bytes, bytes, words("-1"))
            val pairs = "i32x4 0x00008080 0x80800000 0x80808080 0x01010101"
            witness(
                0x113, "i32x4 -32768 -32769 0x7fff0000 0x80000003",
                pairs, pairs, "i32x4 0 -1 0x80000000 0x7fffffff",
            )
            assertEquals((0x100..0x113).toSet(), checked)
        } finally {
            store.cancel()
        }
    }
}
