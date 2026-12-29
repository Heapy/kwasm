package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.ScalarJoin
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.ScalarRow
import io.heapy.kwasm.ir.lowerScalarBody
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.scheduleVectorLoads
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class VectorFusionTest {
    private val v = ValType.V128
    private val i = ValType.I32
    private val load = Simd.Memory(checkNotNull(SimdOperator.fromCode(0)), 0, 0, 2u)
    private val add = checkNotNull(SimdOperator.fromCode(0xae)?.plain)
    private val config = StoreConfig(fuelEnabled = true, initialFuel = 80_000, canonicalizeNaNs = true)
    private val stepped = config.copy(instructionCosts = InstructionCostTable { 1L })
    private val enabled = USE_REGISTER_SUPERINSTRUCTIONS && USE_VECTOR_FUSION

    private fun Module.plan(index: Int, fusion: Boolean) = assertNotNull(planRegisterBody(
        index, functions[index].body, ControlKind.Function, null, false, superinstructions = true,
        vectorFusion = fusion, canonicalizeNaNs = true,
    )).also { it.verifyStackMaps(this, index) }

    @Test
    fun onlyAUniqueLastUseInTheRightSlotAndControlRegionCanFuse() {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            types += FuncType(listOf(v, i), listOf(v))
            functions += Function(0, emptyList(), listOf(LocalGet(0), LocalGet(1), load, add))
            functions += Function(0, emptyList(), listOf(LocalGet(0),
                Instr.Block(BlockType.Single(v), listOf(LocalGet(1), load)), add))
            functions += Function(0, listOf(v), listOf(LocalGet(0), LocalGet(1), load, Instr.LocalTee(2), add))
            functions += Function(0, emptyList(), listOf(LocalGet(0), LocalGet(1), load, Instr.Nop, add))
        }
        assertEquals(1, module.plan(0, true).superinstructions)
        for (index in 1..3) assertEquals(0, module.plan(index, true).superinstructions)
        fun rejected(change: (ScalarRow) -> Unit) {
            val graph = assertNotNull(module.lowerScalarBody(
                0, module.functions[0].body, ControlKind.Function, null, false,
            ))
            val consumer = graph.rows.single { it.opcode == ScalarOp.SIMD }
            change(consumer)
            graph.scheduleVectorLoads()
            assertFalse(graph.rows.any { it.opcode == RegisterOp.LOAD_VECTOR })
            assertFalse(graph.rows.single { it.opcode == ScalarOp.SIMD_MEMORY }.omitted)
        }
        rejected { it.rightName = 0 }
        rejected { it.right++ }
        rejected { it.lastReads = 0 }
        rejected { it.entry = ScalarJoin(-100, 4) }
        rejected { it.offset++ }
    }

    @Test
    fun everyEligibleConsumerPreservesThePlanCostAndExactArithmetic(): Unit = runBlocking {
        val operators = SimdOperator.entries.filter { op ->
            op.memoryBytes == 0 && op.result == v && op.inputs.isNotEmpty() && op.inputs.all { it == v }
        }
        val module = validatedModule(ModuleFeatures(halfPrecision = true)) {
            memories += Memory(MemoryType(Limits(1u, null)))
            for (op in operators) {
                val peers = op.inputs.size - 1
                types += FuncType(List(peers) { v } + i, listOf(v))
                val consumer = op.plain ?: Simd.Shuffle(0x1f00_0718_1115_030aL, 0x0112_0e03_0700_1716L)
                functions += Function(types.lastIndex, emptyList(), (0..peers).map(::LocalGet) + load + consumer)
            }
        }
        val fast = instance(module, config)
        val slow = instance(module, stepped)
        for ((index, op) in operators.withIndex()) {
            val separate = module.plan(index, false)
            val fused = module.plan(index, true)
            val context = op.mnemonic
            assertEquals(1, fused.superinstructions, context)
            assertEquals(separate.sites.size - 1, fused.sites.size, context)
            assertEquals(separate.code.size - RegisterOp.WIDTH, fused.code.size, context)
            assertEquals(separate.peak, fused.peak, context)
            assertEquals(separate.frameCost, fused.frameCost, context)
            assertEquals(RegisterOp.LOAD_VECTOR, fused.code[0] and 255, context)
            assertEquals(op.inputs.size, fused.sites[0].pc, context)
            val a = vector(0x7f80_1234_3f80_0001, -127)
            val b = vector(0x7fc0_0000_3f7f_fffe, 0x4000_0000_7f80_0000L)
            val c = vector(0x7f80_0000_bf80_0000, -0x1111_2222_3333_4444L)
            for (guest in listOf(slow, fast)) guest.memories[0].store(5, c.bytes)
            val args = listOf(a, b).take(op.inputs.size - 1) + Value.I32(3)
            val result = fast.invokeFunction(index, args)
            assertEquals(slow.invokeFunction(index, args), result, context)
            if (op.subOpcode == 0x105) {
                val value = result.single() as Value.V128
                assertEquals(0, value.word(0).toInt())
                assertEquals(0x7fc0_0000, (value.word(0) ushr 32).toInt())
            }
            assertEquals(slow.store.fuel, fast.store.fuel, context)
        }
        assertTrue(operators.size > 100)
        assertEquals(operators.size.toLong(), fast.store.registerEntries)
        assertEquals(if (enabled) operators.size else 0, fast.store.codeCacheStats().registerSuperinstructions)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun aFaultInTheGroupReplaysOnlyTheLoadAndChargesItOnce(): Unit = runBlocking {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            types += FuncType(listOf(i, v), listOf(v))
            globals += Global(GlobalType(i, Mutability.VAR), listOf(I32Const(0)))
            functions += Function(0, emptyList(), listOf(
                Instr.GlobalGet(0), I32Const(1), Numeric(0x6a), Instr.GlobalSet(0),
                LocalGet(1), LocalGet(0), load, add,
            ))
        }
        val fast = instance(module, config)
        val slow = instance(module, stepped)
        val args = listOf(Value.I32(65519), vector(11, -43))
        val expected = assertFailsWith<ExecutionTrap> { slow.invokeFunction(0, args) }
        val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, args) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
        assertEquals(slow.store.fuel, fast.store.fuel)
        assertEquals(config.initialFuel - 7, fast.store.fuel)
        assertEquals(Value.I32(1), fast.globals[0].value)
        assertEquals(1L, fast.store.registerEntries)
        assertEquals(1L, fast.store.registerExits)
        assertEquals(if (enabled) 1 else 0, fast.store.codeCacheStats().registerSuperinstructions)
        fast.store.cancel()
        slow.store.cancel()
    }
}
