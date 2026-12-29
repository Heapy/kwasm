package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Global
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr.*
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.scalarFlow
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class TerminalProjectionTest {
    private val host = FuncType(emptyList(), listOf(ValType.I32))
    private val pair = listOf(ValType.I64, ValType.I32)
    private val program = validatedModule {
        types += host
        types += FuncType(emptyList(), pair)
        types += FuncType(listOf(ValType.I32, ValType.I32), pair)
        imports += Import("test", "publish", ImportDesc.Function(0))
        globals += Global(GlobalType(ValType.I32, Mutability.VAR), listOf(I32Const(0)))
        val arms = If(BlockType.Single(ValType.I32),
            listOf(I32Const(24), Call(0), Numeric(0x6a)), listOf(I32Const(5)))
        functions += Function(2, emptyList(), listOf(Loop(BlockType.TypeIndex(1), listOf(
            GlobalGet(0), I32Const(1), Numeric(0x6a), GlobalSet(0),
            Block(BlockType.Empty, listOf(LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0), BrIf(1))),
            I64Const(0x1_0000_0002L), LocalGet(1), arms, Return,
        ))))
    }

    private data class State(
        val locals: List<Value>, val operands: List<Value>, val pcs: List<Pair<ControlKind, Int>>,
        val global: Value, val effects: List<Value>,
    )

    private suspend fun run(stepped: Boolean, branch: Int, balance: Long): Pair<State?, Long> = coroutineScope {
        val store = Store(StoreConfig(fuelEnabled = true, initialFuel = balance,
            listener = if (stepped) StepInterpreter else null, fuelExhaustionPolicy = FuelExhaustionPolicy.Suspend))
        if (!stepped) store.enableTerminalExits()
        try {
            val effects = mutableListOf<Value>()
            lateinit var guest: Instance
            guest = Instance(store, program, ResolvedImports(functions = listOf(HostImport(host) {
                effects += guest.globals.single().value
                listOf(Value.I32(18))
            })))
            val invocation = async(start = CoroutineStart.UNDISPATCHED) {
                guest.invokeFunction(1, listOf(Value.I32(7), Value.I32(branch)))
            }
            val saved = if (balance == 200L) null else {
                store.awaitSnapshotCapturable()
                val image = store.captureSnapshotState(guest)
                val frame = image.frames.single()
                assertEquals(1, frame.functionIndex)
                assertEquals(0L, store.fuel)
                State(frame.locals(), image.valueStack(), frame.controls.map { it.kind to it.pc },
                    guest.globals.single().value, effects.toList()).also { store.addFuel(200 - balance) }
            }
            assertEquals(listOf(Value.I64(0x1_0000_0002L), Value.I32(if (branch == 1) 42 else 5)), invocation.await())
            assertEquals(if (branch == 1) listOf(Value.I32(7)) else emptyList(), effects)
            if (balance == 200L && !stepped) {
                assertEquals(1L, store.code.registers.entries)
                assertEquals(1L, store.code.registers.exits)
            }
            saved to 200L - store.fuel
        } finally {
            store.cancel()
        }
    }

    @Test
    fun terminalCallAndReturnPublishGlobalsAndFullOperandsAtEveryFuelPrefix(): Unit = runBlocking {
        withTimeout(60_000) {
            val loop = program.functions.single().body.single() as Loop
            fun plan(terminal: Boolean) = program.planRegisterBody(1, loop.body, ControlKind.Loop,
                null, false, loop.blockType, terminalExits = terminal)
            assertNull(plan(false))
            assertNotNull(plan(true)).verifyStackMaps(program, 1)
            for (branch in 0..1) {
                val complete = run(true, branch, 200)
                assertEquals(complete, run(false, branch, 200))
                for (balance in 0L until complete.second) {
                    val reference = run(true, branch, balance)
                    assertNotNull(reference.first)
                    assertEquals(complete.second, reference.second)
                    assertEquals(reference, run(false, branch, balance), "branch=$branch fuel=$balance")
                }
            }
        }
    }

    @Test
    fun unpaidExitsCanLeaveLargerDeclaredTuplesUnreachable() {
        for (exit in listOf(Br(1), Return)) {
            val module = validatedModule {
                types += FuncType(emptyList(), emptyList())
                types += FuncType(emptyList(), pair)
                functions += Function(0, emptyList(), listOf(
                    Loop(BlockType.TypeIndex(1), listOf(I32Const(0), BrIf(0), exit)), Drop(), Drop(),
                ))
            }
            val loop = module.functions.single().body.first() as Loop
            for (cached in listOf(false, true)) {
                val graph = module.scalarFlow(0, loop.body, ControlKind.Loop, loop.blockType, cached, terminalExits = true)
                assertNotNull(graph)
                assertEquals(1, graph.loops.size)
            }
        }
    }

    @Test
    fun aCallWithAnyRouteBackThroughATableCannotBeCut() {
        val module = validatedModule {
            types += host
            imports += Import("test", "decision", ImportDesc.Function(0))
            functions += Function(0, emptyList(), listOf(Loop(BlockType.Empty, listOf(
                Block(BlockType.Empty, listOf(Call(0), BrTable(intArrayOf(0, 1), 0))),
            )), I32Const(1)))
        }
        val loop = module.functions.single().body[0] as Loop
        assertNotNull(module.scalarFlow(1, listOf(0)))
        assertNull(module.planRegisterBody(1, loop.body, ControlKind.Loop, null, false, terminalExits = true))
    }
}
