package io.heapy.kwasm.tck

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class RoundingVariantsTest {
    private val features = ModuleFeatures(roundingVariants = true)

    @Test
    fun binaryEncodingIsGatedAndUnrelatedToTheEightSaturatingConversions() {
        val text = "(module (func (param f32) (result f32) local.get 0 f32.sqrt_ceil))"
        val bytes = WatComposer.compose(text)
        assertContentEquals("2000fc80010b".hexToByteArray(), bytes.copyOfRange(bytes.size - 6, bytes.size))
        assertEquals("rounding-mode-control", assertFailsWith<UnsupportedFeature> { Module.decode(bytes) }.feature)
        val module = Module.decode(bytes, features = features)
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module) }
        val invalid = WatComposer.compose(text.replace("f32.sqrt_ceil", "f64.convert_floor_i64_u"))
        assertFailsWith<InvalidModule> { Module.decode(invalid, features = features) }
    }

    @Test
    fun directedOperationsKeepSpecialValuesAndCanonicalArithmeticNaNs(): Unit = runBlocking {
        val text = """
            (module (func (export "run") (result f64 f64 f64 f64 f64 f64 f32 f32 f32 f32)
              f64.const 2 f64.const 2 f64.sub_floor
              f64.const -1 f64.const 1 f64.add_ceil
              f64.const 0 f64.const -1 f64.div_floor
              f64.const -0 f64.sqrt_ceil
              f64.const 1 f64.const -0 f64.div_trunc
              f64.const -inf f64.const -0 f64.mul_floor
              f64.const -0x1p-1074 f32.demote_floor_f64
              f64.const -0x1p-1074 f32.demote_ceil_f64
              f32.const 0x1.fffffep127 f32.const 2 f32.mul_trunc
              f32.const nan:0x42 f32.sqrt_floor))
        """
        val module = Module.decode(WatComposer.compose(text), features = features)
        for (mode in CorpusMode.entries) {
            val store = mode.store()
            try {
                val result = Instance(store, module, ResolvedImports()).invoke("run")
                assertEquals(
                    listOf(Long.MIN_VALUE, 0L, Long.MIN_VALUE, Long.MIN_VALUE, Double.NEGATIVE_INFINITY.toRawBits(), 0x7ff8000000000000L),
                    result.take(6).map { (it as Value.F64).v.toRawBits() },
                )
                assertEquals(
                    listOf(Int.MIN_VALUE + 1, Int.MIN_VALUE, 0x7f7fffff, 0x7fc00000),
                    result.drop(6).map { (it as Value.F32).v.toRawBits() },
                )
            } finally {
                store.cancel()
            }
        }
    }
}
