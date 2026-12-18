package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.Fusion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class FusionTest {
    private val get = Instr.FcIndex(0x20, 0)
    private val set = Instr.FcIndex(0x21, 0)
    private fun plan(vararg operations: Instr): ByteArray? {
        val body = FrozenInstructions.Builder().freeze(operations.toList())
        return Fusion.plan(ExecutableBody(body), twoSlot = false)
    }

    @Test
    fun matchingUsesNormalizedOpcodesAndStopsBeforeRuntimeExits() {
        val left = plan(get, Instr.I32Const(8), Instr.Plain(0x6A), set)
        val right = plan(get, Instr.I32Const(8), Instr.Simple(0x6A), set)
        assertContentEquals(left, right)
        assertEquals(Fusion.encode(Fusion.PAIR_SET, 4), assertNotNull(left)[0])
        val wide = Instr.Load(0x28, align = 2, offset = 1uL shl 32)
        assertNull(plan(get, wide, set))
        assertNull(plan(get, Instr.Load(0x28, 2, 0u, 4096), set))
        val partial = assertNotNull(plan(get, Instr.Load(0x28, 2, 0u), wide, set))
        assertEquals(Fusion.encode(Fusion.LOAD, 2), partial.first())
        assertEquals(0, partial[1].toInt())
    }

    @Test
    fun noFusionConsumesAnAddressBeforeAMemory64SideExit(): Unit = runBlocking {
        for (offset in listOf(0uL, 1uL shl 32)) {
            val module = ModuleBuilder().apply {
                memories += Memory(MemoryType(Limits(1u, null, indexType = IndexType.I64)))
                types += FuncType(listOf(ValType.I64), listOf(ValType.I32))
                functions += Function(0, emptyList(), listOf(get, Instr.Load(0x28, 2, offset)))
            }.build(ByteArray(0)).also(ModuleValidator::validate)
            for (costs in listOf(null, InstructionCostTable { 1L })) {
                val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 10, instructionCosts = costs))
                val instance = Instance(store, module, ResolvedImports())
                instance.memories.single().storeI32(13, 42)
                val args = listOf(Value.I64(13))
                if (offset == 0uL) {
                    assertEquals(listOf(Value.I32(42)), instance.invokeFunction(0, args))
                } else {
                    val trap = assertFailsWith<WasmTrap> { instance.invokeFunction(0, args) }
                    assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
                    assertEquals(1, trap.guestStack.single().instructionIndex)
                }
                assertEquals(8, store.fuel)
            }
        }
    }

    @Test
    fun pauseOnBackedgePublishesTheOuterLoopAndResumesWithoutRecharging(): Unit = runBlocking {
        val update = listOf(get, Instr.I32Const(42), Instr.Simple(0x6A), set, Instr.Br(1), Instr.Unreachable)
        val loop = listOf(get, Instr.Simple(0x45), Instr.If(BlockType.Empty, update, emptyList()))
        val module = ModuleBuilder().apply {
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(0, listOf(ValType.I32), listOf(Instr.Loop(BlockType.Empty, loop), get))
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        val requested = CompletableDeferred<PauseHandle>()
        val config = StoreConfig(fuelEnabled = true, initialFuel = 20)
        val listener = object : ExecutionListener {
            override fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {
                if (store.stack.frames.lastOrNull()?.controls?.lastOrNull()?.kind == ControlKind.Loop) {
                    requested.complete(store.requestPause())
                }
            }
        }
        val store = Store(config.copy(listener = listener))
        val instance = Instance(store, module, ResolvedImports())
        val invocation = async { instance.invokeFunction(0, emptyList()) }
        val handle = withTimeout(5_000) { requested.await().also { it.awaitPaused() } }
        val snapshot = try {
            store.captureSnapshotState(instance)
        } finally {
            handle.resume()
        }
        assertEquals(11, snapshot.fuel)
        val controls = snapshot.frames.single().controls
        assertEquals(2, controls.size)
        assertEquals(0, controls.last().pc)
        val expected = listOf(Value.I32(42))
        assertEquals(expected, invocation.await())
        assertEquals(7, store.fuel)

        val target = Instance(Store(config), module, ResolvedImports())
        target.store.restoreSnapshotState(target, snapshot)
        assertEquals(expected, target.resume())
        assertEquals(store.fuel, target.store.fuel)
    }

    @Test
    fun longExpressionsRespectEachFuelAndCheckpointBoundary(): Unit = runBlocking {
        val body = buildList<Instr> {
            add(get)
            repeat(62) {
                add(Instr.I32Const(1))
                add(Instr.Plain(0x6A))
            }
            add(set)
            add(get)
        }
        val module = ModuleBuilder().apply {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), body)
        }.build(ByteArray(0)).also(ModuleValidator::validate)
        val fusions = assertNotNull(plan(*body.toTypedArray()))
        assertEquals(Fusion.encode(Fusion.EXPRESSION, 126), fusions[0])
        val args = listOf(Value.I32(-20))
        for (fuel in 0..body.size) {
            val store = Store(StoreConfig(fuelEnabled = true, initialFuel = fuel.toLong()))
            val instance = Instance(store, module, ResolvedImports())
            if (fuel < body.size) {
                val trap = assertFailsWith<WasmTrap> { instance.invokeFunction(0, args) }
                assertEquals(TrapKind.OUT_OF_FUEL, trap.kind)
            } else {
                assertEquals(listOf(Value.I32(42)), instance.invokeFunction(0, args))
            }
            assertEquals(0, store.fuel)
        }
        for (interval in 1..body.size) {
            val store = Store(StoreConfig(checkpointInterval = interval, fuelEnabled = true, initialFuel = 200))
            val instance = Instance(store, module, ResolvedImports())
            assertEquals(listOf(Value.I32(42)), instance.invokeFunction(0, args), "interval=$interval")
            assertEquals(200L - body.size, store.fuel)
        }
    }
}
