package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ExecutionProfileTest {
    private val fuel = StoreConfig(fuelEnabled = true, initialFuel = 10_000)
    private val paths = listOf(
        StoreConfig(), StoreConfig(checkpointMode = CheckpointMode.CompiledOutEquivalent),
        fuel, fuel.copy(instructionCosts = InstructionCostTable { 1L }),
    )

    private fun program() = validatedModule {
        types += FuncType(emptyList(), emptyList())
        functions += Function(0, emptyList(), emptyList())
        functions += Function(0, emptyList(), listOf(Instr.Call(0), Instr.Call(0, tail = true)))
    }

    @Test
    fun emptyBodiesAndTailCallsUseModuleLocalIdentities(): Unit = runBlocking {
        val a = program()
        val b = program()
        val store = Store()
        try {
            store.enableProfiling()
            val first = Instance(store, a, ResolvedImports())
            val second = Instance(store, b, ResolvedImports())
            first.invokeFunction(1, emptyList())
            assertNull(store.functionProfile(b, 0))
            second.invokeFunction(0, emptyList())
            assertEquals(FunctionProfile(2, 0), store.functionProfile(a, 0))
            assertEquals(FunctionProfile(1, 0), store.functionProfile(a, 1))
            assertEquals(FunctionProfile(1, 0), store.functionProfile(b, 0))
            assertNull(store.functionProfile(b, 1))
            assertEquals(4L, store.executionProfile()?.functions)
            assertEquals(1, store.codeCacheStats().plannedBodies)
            assertFailsWith<IllegalStateException> { store.enableProfiling() }
        } finally {
            store.cancel()
        }
    }

    @Test
    fun aRecursiveExitOnlyCountsCallsThatEntered() = runBlocking {
        val module = I32Fixtures.recursive()
        for (cfg in paths) {
            val guest = I32Fixtures.instance(module, cfg)
            val store = guest.store
            store.enableProfiling()
            try {
                val result = guest.invokeFunction(0, listOf(Value.I32(160), Value.I32(0)))
                assertEquals(listOf(Value.I32(12_880)), result)
                assertEquals(FunctionProfile(161, 0), store.functionProfile(module, 0))
                val profile = checkNotNull(store.executionProfile())
                assertEquals(161L, profile.functions)
                if (cfg.instructionCosts == null) {
                    assertTrue(profile.registerEntries > 0)
                    assertEquals(1L, profile.interpreterExits)
                    assertEquals(1L, profile.rejections[Rejection.Depth])
                } else assertEquals(0L, profile.registerEntries)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun leafAndIsolatedLoopsChargeOnlyTakenEdgesToTheEnclosingFunction() = runBlocking {
        val loop = Instr.Loop(BlockType.Empty, listOf(
            Instr.LocalGet(0), Instr.I32Const(1), Instr.Numeric(0x6b), Instr.LocalTee(0), Instr.BrIf(0),
        ))
        for (prefix in listOf(emptyList(), listOf(Instr.RefNull(HeapType.Extern), Instr.Drop()))) {
            val module = I32Fixtures.module(parameters = 1, body = prefix + loop + Instr.LocalGet(0))
            for (config in paths) {
                val guest = I32Fixtures.instance(module, config)
                val store = guest.store
                store.enableProfiling()
                try {
                    for (n in listOf(1, 17)) {
                        assertEquals(listOf(Value.I32(0)), guest.invokeFunction(0, listOf(Value.I32(n))))
                    }
                    val profile = checkNotNull(store.executionProfile())
                    assertEquals(2L, profile.functions)
                    assertEquals(16L, profile.backedges)
                    assertEquals(FunctionProfile(2, 16), store.functionProfile(module, 0))
                    assertEquals(if (config.instructionCosts == null) 2L else 0L, profile.registerEntries)
                    assertEquals(0L, profile.interpreterExits)
                } finally {
                    store.cancel()
                }
            }
        }
    }

    @Test
    fun profiledLeafPlansDecodePackedArithmeticWithNarrowAndWideResults() = runBlocking {
        // The register encoder packs the multiply into the right operand of the subtraction.
        val difference = listOf(
            Instr.LocalGet(0), Instr.LocalGet(1), Instr.I32Const(3), Instr.Numeric(0x6c), Instr.Numeric(0x6b),
        )
        for (result in listOf(ValType.I32, ValType.I64)) {
            val wide = result == ValType.I64
            val body = if (wide) difference + Instr.Numeric(0xac) else difference
            val module = validatedModule {
                types += FuncType(listOf(ValType.I32, ValType.I32), listOf(result))
                functions += Function(0, emptyList(), listOf(Instr.Loop(BlockType.Single(result), body)))
            }
            val expected = if (wide) Value.I64(-15) else Value.I32(-15)
            for (config in paths) {
                val guest = I32Fixtures.instance(module, config)
                val store = guest.store
                store.enableProfiling()
                try {
                    assertEquals(listOf(expected), guest.invokeFunction(0, listOf(Value.I32(6), Value.I32(7))))
                    assertEquals(FunctionProfile(1, 0), store.functionProfile(module, 0))
                    val profile = checkNotNull(store.executionProfile())
                    assertEquals(if (config.instructionCosts == null) 1L else 0L, profile.registerEntries)
                    assertEquals(0L, profile.interpreterExits)
                    if (config.fuelEnabled) assertEquals(config.initialFuel - 1 - body.size, store.fuel)
                } finally {
                    store.cancel()
                }
            }
        }
    }

    @Test
    fun aDirectCallMissKeepsItsEntryAndRefusalWhenReplaying() = runBlocking {
        val module = I32Fixtures.module(parameters = 1, body = listOf(
            Instr.LocalGet(0), Instr.I32Const(8), Instr.Numeric(0x6c), Instr.LocalGet(0), Instr.Numeric(0x6a),
            Instr.LocalGet(0), Instr.Numeric(0x6d),
        ))
        val guest = I32Fixtures.instance(module)
        val store = guest.store
        store.enableProfiling()
        try {
            assertEquals(listOf(Value.I32(9)), guest.invokeFunction(0, listOf(Value.I32(1))))
            store.stack.values.addLastI32(0)
            guest.prepareCall(0, tail = false)
            assertEquals(1, store.stack.frames.size)
            assertEquals(0, store.stack.frames.last().nextInstructionIndex)
            assertEquals(FunctionProfile(2, 0), store.functionProfile(module, 0))
            val profile = checkNotNull(store.executionProfile())
            assertEquals(2L, profile.registerEntries)
            assertEquals(1L, profile.interpreterExits)
            assertEquals(1L, profile.rejections[Rejection.Arithmetic])
        } finally {
            store.stack.clear()
            store.cancel()
        }
    }

    @Test
    fun overflowPreservesTotalsAndEarlierProfiles() {
        val counters = ExecutionCounters(false)
        val module = program()
        val first = module.functions[0].body
        counters.select(first).entries++
        val builder = FrozenInstructions.Builder()
        repeat(MAX_PLANNED_BODIES_PER_STORE - 1) { counters.select(builder.freeze(emptyList())).entries++ }
        val extra = counters.select(module.functions[1].body)
        extra.entries++
        extra.backedges += 3
        counters.select(first).entries++
        assertEquals(FunctionProfile(2, 0), counters.function(module, 0))
        assertNull(counters.function(module, 1))
        val totals = counters.snapshot(RegisterSpecializer())
        assertEquals(MAX_PLANNED_BODIES_PER_STORE + 2L, totals.functions)
        assertEquals(3L, totals.backedges)
    }
}
