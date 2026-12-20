package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.ir.lower
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class ScalarOperatorTest {
    @Test
    fun signaturesAndTrapEffectsAgreeWithExecutionOnBothDispatchPaths(): Unit = runBlocking {
        assertNull(numericOperator(0x44))
        assertNull(numericOperator(0xC5))
        assertNull(numericOperator(0x1_006A))
        assertNull(numericOperator(0x08FC))
        assertFailsWith<IllegalArgumentException> { Instr.Numeric(0x7FD) }
        val operators = buildList {
            for (opcode in 0x45..0xC4) add(Instr.Numeric(opcode))
            repeat(8) { add(Instr.Numeric((it shl 8) or 0xFC)) }
        }
        for (op in operators) {
            val word = lower(op)
            assertSame(op, Instr.Numeric(op.opcode))
            assertSame(op, word.numeric)
            assertEquals(op.mayTrap, word.mayTrap)
            val pure = op.input == ValType.I32 && op.result == ValType.I32 && !op.mayTrap
            assertEquals(if (pure) op.arity else 0, word.pureI32Arity)
        }
        for (other in listOf(Instr.LocalGet(0), Instr.LocalSet(0), Instr.Nop, Instr.Call(0), Instr.Load(0x28, 0, 0u))) {
            assertNull(lower(other).numeric)
            assertEquals(0, lower(other).pureI32Arity)
        }
        val module = ModuleBuilder().apply {
            for (op in operators) {
                val parameters = List(op.arity) { op.input }
                types += FuncType(parameters, listOf(op.result))
                functions += Function(types.lastIndex, emptyList(), parameters.indices.map { Instr.LocalGet(it) } + op)
            }
        }.build(byteArrayOf(0, 0x61, 0x73, 0x6D, 1, 0, 0, 0)).also(ModuleValidator::validate)
        val scalar = StoreConfig(fuelEnabled = true, initialFuel = 10_000, instructionCosts = InstructionCostTable { 1L })
        for (config in listOf(StoreConfig(), scalar)) {
            val store = Store(config)
            try {
                val instance = Instance(store, module, ResolvedImports())
                operators.forEachIndexed { index, op ->
                    val (normal, edge) = when (op.input) {
                        ValType.I32 -> Value.I32(1) to Value.I32(0)
                        ValType.I64 -> Value.I64(1) to Value.I64(0)
                        ValType.F32 -> Value.F32(1f) to Value.F32(Float.NaN)
                        ValType.F64 -> Value.F64(1.0) to Value.F64(Double.NaN)
                        else -> error("invalid scalar type")
                    }
                    val result = instance.invokeFunction(index, List(op.arity) { normal })
                    assertEquals(op.result, result.single().valueType(), op.toString())
                    val arguments = List(op.arity) { edge }
                    if (op.mayTrap) {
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
