package io.heapy.kwasm.tck

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.wat.WatComposer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class WideArithmeticTest {
    private val features = ModuleFeatures(wideArithmetic = true)
    private val text = """
        (module
          (func (export "add") (param i64 i64 i64 i64) (result i64 i64)
            (i64.add128 (local.get 0) (local.get 1) (local.get 2) (local.get 3)))
          (func (export "sub") (param i64 i64 i64 i64) (result i64 i64)
            local.get 0 local.get 1 local.get 2 local.get 3 i64.sub128)
          (func (export "signed") (param i64 i64) (result i64 i64)
            local.get 0 local.get 1 i64.mul_wide_s)
          (func (export "unsigned") (param i64 i64) (result i64 i64)
            (i64.mul_wide_u (local.get 0) (local.get 1))))
    """.trimIndent()
    // wasm-tools 1.264.0 parse, followed by validate --features wide-arithmetic.
    private val binary = (
            "0061736d0100000001110260047e7e7e7e027e7e60027e7e027e7e0305040000010107210403" +
            "6164640000037375620001067369676e6564000208756e7369676e656400030a2d040c002000" +
            "200120022003fc130b0c002000200120022003fc140b080020002001fc150b080020002001fc" +
            "160b"
        ).hexToByteArray()

    @Test
    fun optInIsIndependentOfCoreAndChecksEveryOperand() {
        assertContentEquals(binary, WatComposer.compose(text))
        val denied = assertFailsWith<UnsupportedFeature> { Module.decode(binary) }
        assertEquals("wide-arithmetic", denied.feature)
        val module = Module.decode(binary, features = features)
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module) }
        ModuleValidator.validate(module, features = features)
        for (code in listOf(18, 23)) {
            val invalid = binary.copyOf().apply { this[lastIndex - 1] = code.toByte() }
            assertFailsWith<WasmDecodeException> { Module.decode(invalid, features = features) }
        }
        for (op in listOf("i64.add128", "i64.sub128", "i64.mul_wide_s", "i64.mul_wide_u")) {
            for (bad in listOf("i64.const 0 $op", "unreachable i32.const 0 $op", "unreachable $op drop i32.const 1")) {
                val input = WatComposer.compose("(module (func (result i64 i64) $bad))")
                assertFailsWith<InvalidModule>(bad) { Module.decode(input, features = features) }
            }
        }
    }

    @Test
    fun bothResultWordsMatchIndependentBase65536Arithmetic(): Unit = runBlocking {
        val module = Module.decode(binary, features = features)
        val edges = listOf(0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0xffff_ffffL, 1L shl 32, -37L)
        for (mode in listOf(CorpusMode.Default, CorpusMode.Stepped)) {
            val guest = Instance(mode.store(), module, ResolvedImports())
            val random = Random(128)
            suspend fun check(a: Long, b: Long, c: Long, d: Long) {
                val pair = listOf(Value.I64(a), Value.I64(c))
                val operands = listOf(Value.I64(a), Value.I64(b), Value.I64(c), Value.I64(d))
                val start = guest.store.fuel
                assertEquals(compute(a, b, c, d, "add"), guest.invoke("add", operands))
                assertEquals(compute(a, b, c, d, "sub"), guest.invoke("sub", operands))
                assertEquals(compute(a, a shr 63, c, c shr 63, "mul"), guest.invoke("signed", pair))
                assertEquals(compute(a, 0L, c, 0L, "mul"), guest.invoke("unsigned", pair))
                if (mode == CorpusMode.Stepped) assertEquals(16L, start - guest.store.fuel)
            }
            try {
                for (a in edges) for (b in edges) check(a, b, b, a)
                repeat(512) { check(random.nextLong(), random.nextLong(), random.nextLong(), random.nextLong()) }
            } finally {
                guest.store.cancel()
            }
        }
    }

    private fun compute(a: Long, b: Long, c: Long, d: Long, operation: String): List<Value> {
        fun digits(low: Long, high: Long) = LongArray(8) {
            ((if (it < 4) low else high) ushr (16 * (it % 4))) and 0xffff
        }
        val left = digits(a, b)
        val right = digits(c, d)
        val result = LongArray(8)
        var carry = 0L
        for (i in result.indices) {
            val sum = carry + when (operation) {
                "add" -> left[i] + right[i]
                "sub" -> left[i] - right[i]
                else -> (0..i).sumOf { j -> left[j] * right[i - j] }
            }
            result[i] = sum and 0xffff
            carry = sum shr 16
        }
        return List(2) { word -> Value.I64((0..3).sumOf { result[word * 4 + it] shl (16 * it) }) }
    }
}
