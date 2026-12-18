package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.NumericSignature
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericSignature
import io.heapy.kwasm.binary.saturatingConversion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class ScalarOperatorTest {
    @Test
    fun signaturesAndTrapEffectsAgreeWithExecutionOnBothDispatchPaths(): Unit = runBlocking {
        assertNull(numericSignature(0x44))
        assertNull(numericSignature(0xC5))
        val operators = buildList<Pair<Instr, NumericSignature>> {
            for (opcode in 0x45..0xC4) add(Instr.Simple(opcode) to assertNotNull(numericSignature(opcode)))
            repeat(8) {
                val opcode = (it shl 8) or 0xFC
                add(Instr.FcIndex(opcode, 0) to saturatingConversion(opcode))
            }
        }
        val module = ModuleBuilder().apply {
            for ((op, signature) in operators) {
                val parameters = List(signature.arity) { signature.input }
                types += FuncType(parameters, listOf(signature.result))
                functions += Function(types.lastIndex, emptyList(), parameters.indices.map { Instr.FcIndex(0x20, it) } + op)
            }
        }.build(byteArrayOf(0, 0x61, 0x73, 0x6D, 1, 0, 0, 0)).also(ModuleValidator::validate)
        val scalar = StoreConfig(fuelEnabled = true, initialFuel = 10_000, instructionCosts = InstructionCostTable { 1L })
        for (config in listOf(StoreConfig(), scalar)) {
            val store = Store(config)
            try {
                val instance = Instance(store, module, ResolvedImports())
                operators.forEachIndexed { index, (op, signature) ->
                    val (normal, edge) = when (signature.input) {
                        ValType.I32 -> Value.I32(1) to Value.I32(0)
                        ValType.I64 -> Value.I64(1) to Value.I64(0)
                        ValType.F32 -> Value.F32(1f) to Value.F32(Float.NaN)
                        ValType.F64 -> Value.F64(1.0) to Value.F64(Double.NaN)
                        else -> error("invalid scalar type")
                    }
                    val result = instance.invokeFunction(index, List(signature.arity) { normal })
                    assertEquals(signature.result, result.single().valueType(), op.toString())
                    val arguments = List(signature.arity) { edge }
                    if (signature.mayTrap) {
                        assertFailsWith<ExecutionTrap>(op.toString()) { instance.invokeFunction(index, arguments) }
                    } else {
                        instance.invokeFunction(index, arguments)
                    }
                }
            } finally {
                store.cancel()
            }
        }
    }
}
