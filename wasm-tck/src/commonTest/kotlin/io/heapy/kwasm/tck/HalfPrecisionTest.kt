package io.heapy.kwasm.tck

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.UnsupportedFeature
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class HalfPrecisionTest {
    private val features = ModuleFeatures(halfPrecision = true)
    private val a = "v128.const i16x8 1 0x8000 0x3c01 0x3e00 0xbc00 0xd200 0x7bff 0x0400"
    private val b = "v128.const i16x8 0x3800 0xc000 0x3c01 0x4000 0x3c00 0xd200 0x3800 0xbc00"
    private val c = "v128.const i16x8 0xbc00 0x8000 0xbc02 0x4001 0x4000 0x3c00 0xbc00 0x8000"

    // Reproduce with node --experimental-wasm-fp16 benchmarks/proposals/fp16.cjs
    private val reference = """
        30 00008033
        31 023c
        120 023c023c023c023c023c023c023c023c
        121 00e07f47
        122 01000080013c003e00bc00d200c10004
        130 01000000013c003e003c0052ff7b0004
        131 0180000001bc00be003c0052fffb0084
        132 000c0080003ce63c007e007eff5b0020
        133 003c00800040004000bc00d2ff7b003c
        134 00000080003c003c00bc00d2ff7b0000
        135 00000080003c003c00bc00d2ff7b0000
        136 00000080003c004000bc00d2ff7b0000
        137 00000000ffff00000000ffff00000000
        138 ffffffff0000ffffffff0000ffffffff
        139 ffff00000000ffffffff000000000000
        13a 0000ffff0000000000000000ffffffff
        13b ffff0000ffffffffffffffff00000000
        13c 0000ffffffff00000000ffffffffffff
        13d 003800c001400043000000d6ff7b00bc
        13e 00b80040000000b800c00000ff7b003c
        13f 00000000023c004200bc8068ff770084
        140 02000000003c003a00bc003c007c0084
        141 010000c0013c003e00bc00d2003800bc
        142 00380080013c0040003c00d2ff7b0004
        143 010000c0013c003e00bc00d2003800bc
        144 00380080013c0040003c00d2ff7b0004
        145 0000000001000100ffffd0ffff7f0000
        146 000000000100010000000000e0ff0000
        147 003c00f88073c07340f4c0f1c0770064
        148 003c00788073c073e079907ac0770064
        149 007c023c008001000000000000000000
        14a 013c01bc000000000000000000000000
        14b 00008033000000800020803f0000c03f
        14e 00bc000010000045003c8068ff770084
        14f 00bc008002c0fcbb004280e8fff70004
    """.trimIndent()

    private fun instruction(op: Int): String {
        if (op == 0x30) return "i32.const 0 f32.load_f16 f32.store"
        if (op == 0x31) return "f32.const 1.00146484375 f32.store_f16"
        val operator = checkNotNull(SimdOperator.fromCode(op))
        val inputs = when (op) {
            0x120 -> "f32.const 1.00146484375"
            0x122 -> "$a f32.const -2.5"
            0x149 -> "v128.const f32x4 65520 1.00146484375 -0 0x1p-24"
            0x14a -> "v128.const f64x2 0x1.0020000000001p0 -0x1.005ffffffffffp0"
            else -> listOf(a, b, c).take(operator.inputs.size).joinToString(" ")
        }
        val suffix = when (op) {
            0x121 -> "6 f32.store"
            0x122 -> "6 v128.store"
            else -> "v128.store"
        }
        return "$inputs ${operator.mnemonic} $suffix"
    }

    @Test
    fun everySupportedInstructionMatchesV8InAllModes(): Unit = runBlocking {
        val expected = reference.lines().associate {
            it.substringBefore(' ').toInt(16) to it.substringAfter(' ').hexToByteArray()
        }
        assertEquals(35, expected.size)
        val text = expected.keys.joinToString("\n") { "(func (export \"$it\") i32.const 48 ${instruction(it)})" }
        val bytes = WatComposer.compose("(module (memory 1) $text)")
        assertEquals("half-precision", assertFailsWith<UnsupportedFeature> { Module.decode(bytes) }.feature)
        val module = Module.decode(bytes, features = features)
        assertFailsWith<UnsupportedFeature> { ModuleValidator.validate(module) }
        val seen = mutableSetOf<Int>()
        for (mode in CorpusMode.entries) {
            val store = if (mode == CorpusMode.Stepped) Store(StoreConfig(
                fuelEnabled = true, initialFuel = 10_000, instructionCosts = InstructionCostTable {
                    seen += it.opcode
                    1L
                },
            )) else mode.store()
            try {
                val guest = Instance(store, module, ResolvedImports())
                val memory = guest.memories.single()
                memory.store(0, byteArrayOf(1, 0))
                for ((op, output) in expected) {
                    memory.store(48, ByteArray(16) { 0x42 })
                    guest.invoke(op.toString())
                    val label = "$mode 0x${op.toString(16)}"
                    assertContentEquals(output, memory.load(48, output.size), label)
                    assertEquals(if (output.size < 16) 0x42 else 0, memory.loadByte(48L + output.size), label)
                }
            } finally {
                store.cancel()
            }
        }
        for (op in expected.keys) assertTrue(((op shl 8) or if (op < 256) 0xfc else 0xfd) in seen)
    }

    @Test
    fun memory64ChecksAlignmentOffsetAndAllBytesBeforeWriting(): Unit = runBlocking {
        for (access in listOf("f32.load_f16", "f32.store_f16")) {
            for (arg in listOf("align=4", "offset=4294967296", "1")) {
                val bytes = WatComposer.compose("(module (memory 1) (func unreachable $access $arg unreachable))")
                assertFailsWith<InvalidModule> { Module.decode(bytes, features = features) }
            }
        }
        val text = """
            (module (memory 1) (memory i64 1)
              (func (export "write") (param i64)
                local.get 0 f32.const -1.5 f32.store_f16 1 offset=1 align=1)
              (func (export "read") (param i64) (result f32)
                local.get 0 f32.load_f16 1 offset=1 align=1))
        """
        val module = Module.decode(WatComposer.compose(text), features = features)
        for (step in listOf(false, true)) {
            val store = Store(StoreConfig(
                fuelEnabled = true, initialFuel = 50, instructionCosts = if (step) InstructionCostTable { 1L } else null,
            ))
            try {
                val guest = Instance(store, module, ResolvedImports())
                val last = listOf(Value.I64(65_533))
                guest.invoke("write", last)
                assertEquals(listOf(Value.F32(-1.5f)), guest.invoke("read", last))
                for (address in listOf(65_534L, -1L)) {
                    for ((name, pc) in listOf("write" to 2, "read" to 1)) {
                        val fuel = store.fuel
                        val trap = assertFailsWith<WasmTrap> { guest.invoke(name, listOf(Value.I64(address))) }
                        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                        assertEquals(pc, trap.guestStack.first().instructionIndex)
                        assertEquals(fuel - pc - 1, store.fuel)
                        assertEquals(0xbe00, guest.memories[1].loadU16(65534))
                        assertEquals(0, guest.memories[0].loadU16(65534))
                    }
                }
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun orderedSelectsAndSignOperationsPreservePayloadsEvenInDeterministicMode(): Unit = runBlocking {
        val x = "v128.const i16x8 0x7c01 0xfc01 0x8000 0 0x3c00 0xbc00 0x7c00 0xfc00"
        val y = "v128.const i16x8 0 0 0 0x8000 0x7c01 0xfc01 0 0"
        val store = CorpusMode.Deterministic.store()
        try {
            for ((code, bits) in listOf(
                "$x f16x8.abs" to "0x7c01 0x7c01 0 0 0x3c00 0x3c00 0x7c00 0x7c00",
                "$x f16x8.neg" to "0xfc01 0x7c01 0 0x8000 0xbc00 0x3c00 0xfc00 0x7c00",
                "$x $y f16x8.pmin" to "0x7c01 0xfc01 0x8000 0 0x3c00 0xbc00 0 0xfc00",
                "$x $y f16x8.pmax" to "0x7c01 0xfc01 0x8000 0 0x3c00 0xbc00 0x7c00 0",
                "$x $y f16x8.min" to "0x7e00 0x7e00 0x8000 0x8000 0x7e00 0x7e00 0 0xfc00",
                "$x $y f16x8.max" to "0x7e00 0x7e00 0 0 0x7e00 0x7e00 0x7c00 0",
                "$x i16x8.trunc_sat_f16x8_s" to "0 0 0 0 1 -1 32767 -32768",
                "$x i16x8.trunc_sat_f16x8_u" to "0 0 0 0 1 0 65535 0",
            )) {
                val text = "(module (func (export \"run\") (result v128 v128) $code v128.const i16x8 $bits))"
                val module = Module.decode(WatComposer.compose(text), features = features)
                val (actual, expected) = Instance(store, module, ResolvedImports()).invoke("run")
                assertEquals(expected, actual, code)
            }
        } finally {
            store.cancel()
        }
    }
}
