package io.heapy.kwasm.tck

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.Store
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.SimdImmediate
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.wat.WatComposer
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** Every assigned fixed-width opcode gets an independently assembled Wasmtime comparison in CI. */
class SimdDifferentialTest {
    private val operators = SimdOperator.entries.filter { it.subOpcode < 0x100 }

    private fun type(type: ValType): String = when (type) {
        ValType.I32 -> "i32"
        ValType.I64 -> "i64"
        ValType.F32 -> "f32"
        ValType.F64 -> "f64"
        ValType.V128 -> "v128"
        else -> error("invalid SIMD operand $type")
    }

    private fun function(op: SimdOperator) = buildString {
        append("(func (export \"v${op.subOpcode}\") (param i32) ")
        if (op.result != null) append("i32.const 80 ")
        if (op.memoryBytes != 0) append("local.get 0 ")
        op.inputs.forEachIndexed { index, input -> append("i32.const ${index * 16} ${type(input)}.load ") }
        append(op.mnemonic)
        when (op.immediate) {
            SimdImmediate.CONSTANT -> append(" i32x4 -1 0 0x11223344 0x80000000")
            SimdImmediate.SHUFFLE -> append(" 0 31 16 15 1 11 21 3 6 8 24 11 29 30 14 0")
            SimdImmediate.MEMORY, SimdImmediate.MEMORY_LANE -> append(" offset=1 align=1")
            else -> Unit
        }
        if (op.laneCount != 0) append(" ${op.laneCount - 1}")
        op.result?.let { append(" ${type(it)}.store") }
        append(")")
    }

    private data class Case(val op: SimdOperator, val address: Int, val memory: ByteArray)

    private fun cases(): List<Case> = buildList {
        val random = Random(0x4b57534d)
        val patterns = listOf(
            "0000000000000000", "ffffffffffffffff", "00807f0180ff017f", "00000080ffffff7f",
            "0000000000000080", "0100000001000080", "0000807f000080ff", "0100807f0100c0ff",
            "010000000000f07f", "ffffffffffffef7f", "000000000000f0ff", "000000000000f03f",
        ).map { it.hexToByteArray() }
        for (op in operators) {
            for ((n, pattern) in patterns.withIndex()) {
                val data = ByteArray(112) { i -> patterns[(n + i / 16) % patterns.size][i % pattern.size] }
                add(Case(op, 48, data))
            }
            repeat(32) { add(Case(op, 48, random.nextBytes(112))) }
            if (op.memoryBytes > 0) {
                val last = 65536 - op.memoryBytes - 1
                for (address in listOf(last, last + 1, -1)) add(Case(op, address, random.nextBytes(112)))
            }
        }
    }

    private fun reference(runner: String, wat: String, cases: List<Case>): ByteBuffer {
        val root = Files.createTempDirectory("kwasm-simd-")
        try {
            val source = Files.writeString(root.resolve("ops.wat"), wat)
            val bytes = ByteBuffer.allocate(117 * cases.size).order(LITTLE_ENDIAN)
            for (case in cases) bytes.put(case.op.subOpcode.toByte()).putInt(case.address).put(case.memory)
            val inputs = Files.write(root.resolve("inputs"), bytes.array())
            val output = root.resolve("results")
            val process = ProcessBuilder(runner, "--simd", source.toString(), inputs.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(output.toFile()).start()
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Wasmtime did not complete")
            }
            assertEquals(0, process.exitValue(), "Wasmtime SIMD reference")
            val results = Files.readAllBytes(output)
            assertEquals(113 * cases.size, results.size)
            return ByteBuffer.wrap(results)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun normalizeArithmeticNaNs(op: Int, bytes: ByteArray) {
        val words = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        when (op) {
            0x5e, in 0x67..0x6a, in 0xe3..0xe9 -> for (i in 80 until 96 step 4) {
                if (words.getInt(i) and 0x7fc00000 == 0x7fc00000) words.putInt(i, 0x7fc00000)
            }
            0x5f, 0x74, 0x75, 0x7a, 0x94, in 0xef..0xf5 -> for (i in 80 until 96 step 8) {
                if (words.getLong(i) and 0x7ff8000000000000L == 0x7ff8000000000000L) {
                    words.putLong(i, 0x7ff8000000000000L)
                }
            }
        }
    }

    @Test
    fun fixedOpcodes(): Unit = runBlocking {
        assertEquals(236, operators.size)
        val wat = operators.joinToString("\n", "(module (memory (export \"memory\") 1)\n", ")") { function(it) }
        val cases = cases()
        val reference = System.getProperty("kwasm.tck.simdReference")?.let { reference(it, wat, cases) }
        val store = Store()
        try {
            val instance = Instance(store, Module.decode(WatComposer.compose(wat)), ResolvedImports())
            val memory = instance.memories.single()
            for ((op, address, input) in cases) {
                memory.store(0, input, 0, 96)
                memory.store(65520, input, 96, 16)
                val trapped = try {
                    instance.invoke("v${op.subOpcode}", listOf(Value.I32(address)))
                    false
                } catch (trap: WasmTrap) {
                    assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                    true
                }
                val actual = memory.load(0, 96) + memory.load(65520, 16)
                assertEquals(address < 0 || address + 1 + op.memoryBytes > 65536, trapped, op.mnemonic)
                if (trapped) assertContentEquals(input, actual, op.mnemonic)
                if (reference == null) continue
                val shouldTrap = reference.get().toInt() != 0
                val expected = ByteArray(112).also { reference.get(it) }
                normalizeArithmeticNaNs(op.subOpcode, expected)
                normalizeArithmeticNaNs(op.subOpcode, actual)
                if (shouldTrap != trapped || !expected.contentEquals(actual)) {
                    val repro = "(module (memory (export \"memory\") 1) ${function(op)})"
                    error("$repro address=$address input=${input.toHexString()} " +
                        "expected=$shouldTrap/${expected.toHexString()} actual=$trapped/${actual.toHexString()}")
                }
            }
            if (reference != null) println("kwasm Wasmtime SIMD: ${operators.size} opcodes, ${cases.size} cases passed")
        } finally {
            store.cancel()
        }
    }
}
