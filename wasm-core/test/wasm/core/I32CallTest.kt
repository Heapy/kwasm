package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.I32Fixtures.recursive
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.planRegisterBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32CallTest {
    @Test
    fun aRecursiveBinaryReturnUsesOneRowAndKeepsItsInstructionCost(): Unit = runBlocking {
        val recurse = listOf(LocalGet(0), I32Const(1), Numeric(0x6b), Call(0))
        fun Module.basicPlan() = checkNotNull(planRegisterBody(
            0, functions.single().body, ControlKind.Function, null, false,
        ))
        fun recursiveResult(ending: List<Instr>) = module(
            parameters = 1,
            locals = 1,
            body = listOf(
                LocalGet(0), Numeric(0x45),
                If(BlockType.Single(ValType.I32), listOf(I32Const(9)), recurse + ending),
            ),
        )
        for (calculation in listOf(
            listOf(I32Const(5), Numeric(0x6a)),
            listOf(LocalGet(0), Numeric(0x6b)),
            listOf(LocalSet(1), LocalGet(0), LocalGet(1), Numeric(0x6c)),
            listOf(LocalGet(0), I32Const(4), Numeric(0x6a), Numeric(0x73)),
            listOf(LocalSet(1), LocalGet(0), LocalGet(1), I32Const(1), Numeric(0x76), Numeric(0x49)),
        )) {
            val module = recursiveResult(calculation + Instr.Return)
            val implicit = instance(recursiveResult(calculation))
            val explicit = instance(module)
            assertEquals(implicit.invokeI32(7), explicit.invokeI32(7))
            assertTrue(explicit.store.code.registers.usedWords > 0)
            // Compare the return fusion in isolation. Pairing can also shorten the implicit form.
            val referencePlan = implicit.module.basicPlan()
            val fusedPlan = module.basicPlan()
            assertEquals(referencePlan.code.size, fusedPlan.code.size)
            assertEquals(referencePlan.frameWords, fusedPlan.frameWords)
            for (interval in listOf(1, 13, 37, 127, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(0, 1, 7, 151)) {
                    assertEquals(reference.invokeI32(n), fast.invokeI32(n))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val trap = assertFailsWith<ExecutionTrap> { reference.invokeI32(6) }
            for (mode in CheckpointMode.entries) {
                val guest = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                assertEquals(reference.invokeI32(4), guest.invokeI32(4))
                val actual = assertFailsWith<ExecutionTrap> { guest.invokeI32(6) }
                assertEquals(trap.kind, actual.kind)
                assertEquals(trap.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun aBranchReturningAnotherLocalKeepsTheOriginalCheckpointBudget(): Unit = runBlocking {
        for (immediate in listOf(false, true)) {
            val module = module(
                parameters = 3,
                body = listOf(
                    Block(
                        BlockType.Empty,
                        listOf(
                            LocalGet(0), if (immediate) I32Const(3) else LocalGet(1), Numeric(0x48), BrIf(0),
                            LocalGet(0), I32Const(1), Numeric(0x6b), LocalGet(1),
                            LocalGet(2), I32Const(7), Numeric(0x6a), Call(0), Instr.Return,
                        ),
                    ),
                    LocalGet(2),
                ),
            )
            for (interval in listOf(1, 13, 17, 47, 127, 16384)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(-1, 2, 3, 5, 151)) {
                    val expected = reference.invokeI32(n, 4, -7)
                    assertEquals(expected, fast.invokeI32(n, 4, -7))
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                if (interval == 16384) assertTrue(fast.store.code.registers.usedWords > 0)
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val trap = assertFailsWith<ExecutionTrap> { reference.invokeI32(15, 4, 9) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(limits = limits, checkpointMode = mode))
                assertEquals(listOf(Value.I32(9)), fast.invokeI32(2, 4, 9))
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(15, 4, 9) }
                assertEquals(trap.kind, actual.kind)
                assertEquals(trap.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun callsPreserveLocalsAndParkedOperandsAtEveryCountdownBoundary(): Unit = runBlocking {
        val module = recursive()
        // Sum 5 .. 12, retaining the left operand in each suspended caller.
        val expected = listOf(Value.I32(68))
        for (interval in 1..24) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            assertEquals(expected, fast.invokeI32(7, 5), "interval=$interval")
            assertEquals(listOf(Value.I32(42)), fast.invokeI32(0, 42))
            assertTrue(fast.store.code.registers.usedWords > 0)
        }
        // The plan uses bounded scratch space. Crossing its limit must still
        // allow a well-formed call deeper than that bounded chain.
        for (mode in CheckpointMode.entries) {
            val fast = instance(module, StoreConfig(checkpointMode = mode))
            assertEquals(listOf(Value.I32(45_150)), fast.invokeI32(300, 0))
            assertEquals(listOf(Value.I32(3)), fast.invokeI32(1, 1))
        }
    }

    @Test
    fun aBranchToAFusedCallChargesItsArgumentBeforePublishingThePause() {
        for (prefix in listOf(
            listOf(Br(0)),
            listOf(LocalGet(0), BrIf(0)),
            listOf(LocalGet(0), BrTable(intArrayOf(0), 0)),
        )) {
            val module = module(
                parameters = 1,
                body = listOf(
                    Block(BlockType.Empty, prefix),
                    LocalGet(0), I32Const(1), Numeric(0x6b), Call(0),
                ),
            )
            val guest = instance(module)
            val store = guest.store
            val root = store.stack.acquireControl(
                ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
            )
            val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 1, 0, root)
            store.stack.frames.addLast(frame)
            store.stack.locals.addLastI32(7)
            val program = checkNotNull(store.code.registers.plan(frame, root))
            val pause = store.requestPause()
            val before = store.meter.remaining
            assertEquals(false, program.execute(store, frame))
            assertEquals(4, root.pc)
            assertEquals(listOf(Value.I32(6)), store.stack.values.toList())
            assertEquals(before - (1 + prefix.size + 3), store.meter.remaining)
            pause.resume()
        }
    }

    @Test
    fun aFusedArgumentSurvivesRestoringTheLastCallThatDidNotFitInScratch(): Unit = runBlocking {
        val module = module(parameters = 1, body = listOf(
            LocalGet(0), If(
                BlockType.Single(ValType.I32),
                listOf(LocalGet(0), LocalGet(0), I32Const(1), Numeric(0x6b), Call(0), Numeric(0x6a)),
                listOf(I32Const(0)),
            ),
        ))
        val body = module.functions.single().body
        val cost = checkNotNull(module.planRegisterBody(0, body, ControlKind.Function, null, false)).frameCost
        // Admit the root and one child. The grandchild must start in ordinary VM state.
        val config = StoreConfig(checkpointInterval = 2 * cost + 1)
        val guest = instance(module, config)
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(7)))
        val store = guest.store
        val frame = store.stack.frames.last()
        val program = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertEquals(false, program.execute(store, frame))

        val state = RuntimeStoreSnapshot(
            guest.captureRuntimeSnapshot(copyMemories = true), store.stack.values.toList(),
            store.stack.snapshotFrames(guest), null, store.fuel, store.meter.remaining,
        )
        assertEquals(listOf(5, 4), state.frames.map { it.controls.last().pc })
        assertEquals(listOf(Value.I32(7), Value.I32(6), Value.I32(5)), state.valueStack())
        val restored = instance(module, config)
        restored.store.restoreSnapshotState(restored, state)
        val reference = instance(module, observed.copy(checkpointInterval = config.checkpointInterval))
        assertEquals(reference.invokeI32(7), restored.resume())
        assertEquals(reference.store.meter.remaining, restored.store.meter.remaining)
    }

    @Test
    fun countdownSurvivesRecursiveArgumentsReturnsAndEarlyExits(): Unit = runBlocking {
        for (rhs in listOf(I32Const(1), LocalGet(1))) {
            val module = module(
                parameters = 1, locals = 1,
                body = listOf(
                    I32Const(1), LocalSet(1),
                    LocalGet(0), I32Const(0), Numeric(0x4a),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(LocalGet(0), LocalGet(0), rhs, Numeric(0x6b), Call(0), Numeric(0x6a)),
                        listOf(I32Const(0)),
                    ),
                ),
            )
            for (interval in (1..48) + listOf(127, 128, 255, 512, 16_384, Int.MAX_VALUE)) {
                val reference = instance(module, observed.copy(checkpointInterval = interval))
                val fast = instance(module, StoreConfig(checkpointInterval = interval))
                for (n in listOf(0, 1, 2, 14, 35)) {
                    assertEquals(reference.invokeI32(n), fast.invokeI32(n))
                    assertEquals(
                        reference.store.meter.remaining, fast.store.meter.remaining,
                        "countdown after $n levels with interval $interval",
                    )
                }
            }
            val limits = ExecutionLimits(maxFrames = 5)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(6) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                val trap = assertFailsWith<ExecutionTrap> { fast.invokeI32(6) }
                assertEquals(expected.kind, trap.kind)
                assertEquals(expected.guestStack, trap.guestStack)
                if (mode == CheckpointMode.Enabled) {
                    assertEquals(reference.store.meter.remaining, fast.store.meter.remaining)
                }
                assertTrue(fast.store.code.registers.usedWords > 0)
            }
        }
    }

    @Test
    fun lowFrameAndValueLimitsKeepTheOriginalTrapAndGuestStack(): Unit = runBlocking {
        val module = recursive()
        for (limits in listOf(
            ExecutionLimits(maxFrames = 7),
            ExecutionLimits(maxValueStackSlots = 1),
            ExecutionLimits(maxValueStackSlots = 11),
        )) {
            val config = StoreConfig(limits = limits)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(21, 0) }
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, config.copy(checkpointMode = mode))
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(21, 0) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun typedIfResumesInsideRecursiveCallersOnFault(): Unit = runBlocking {
        val module = recursive(trap = true)
        val ordinary = instance(module, observed)
        val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(4, -5) }
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, expected.kind)
        assertEquals(5, expected.guestStack.size)
        val fast = instance(module)
        val trap = assertFailsWith<ExecutionTrap> { fast.invokeI32(4, -5) }
        assertEquals(expected.guestStack, trap.guestStack)
        assertEquals(expected.message, trap.message)
        assertTrue(fast.store.code.registers.usedWords > 0)
        assertEquals(listOf(Value.I32(0)), fast.invokeI32(0, 0))
    }

    @Test
    fun aNestedFunctionKeepsItsCallersStackAndCountsTheExistingFrames(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            functions += Function(0, emptyList(), listOf(I32Const(100), LocalGet(0), Call(1), Numeric(0x6a)))
            functions += Function(
                0, emptyList(),
                listOf(
                    Block(
                        BlockType.Empty,
                        listOf(
                            LocalGet(0), I32Const(1), Numeric(0x48), BrIf(0),
                            I32Const(1), LocalGet(0), I32Const(1), Numeric(0x6b), Call(1), Numeric(0x6a), Instr.Return,
                        ),
                    ),
                    LocalGet(0),
                ),
            )
            exports += Export("run", ExportDesc.Function(0))
        }
        val fast = instance(module)
        assertEquals(listOf(Value.I32(117)), fast.invokeI32(17))
        assertTrue(fast.store.code.registers.usedWords > 0)
        for (limit in listOf(ExecutionLimits(maxFrames = 5), ExecutionLimits(maxValueStackSlots = 7))) {
            val ordinary = instance(module, observed.copy(limits = limit))
            val restricted = instance(module, StoreConfig(limits = limit))
            val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(17) }
            val actual = assertFailsWith<ExecutionTrap> { restricted.invokeI32(17) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
        }
    }

    @Test
    fun overwritingALocalPreservesTheOldOperandAtTheSlotLimit(): Unit = runBlocking {
        // One argument and two operand slots leave room for exactly 125 locals.
        for (locals in 125..126) {
            val module = module(
                parameters = 1,
                locals = locals,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(LocalGet(0), I32Const(99), LocalSet(0), LocalGet(0), Numeric(0x6b)),
                    ),
                ),
            )
            val reference = instance(module, observed)
            for (mode in CheckpointMode.entries) {
                val candidate = instance(module, StoreConfig(checkpointMode = mode))
                for (n in listOf(Int.MIN_VALUE, -1, 0, 100, Int.MAX_VALUE)) {
                    assertEquals(listOf(Value.I32(n - 99)), reference.invokeI32(n))
                    assertEquals(reference.invokeI32(n), candidate.invokeI32(n))
                }
                assertEquals(locals == 125, candidate.store.code.registers.usedWords > 0)
            }
        }
    }

    @Test
    fun anUntakenArmCannotExhaustTheValueStack(): Unit = runBlocking {
        val module = module(
            parameters = 1,
            body = listOf(
                LocalGet(0),
                If(
                    BlockType.Single(ValType.I32),
                    listOf(I32Const(42)),
                    listOf(I32Const(15), I32Const(27), Numeric(0x6a)),
                ),
            ),
        )
        val limits = ExecutionLimits(maxValueStackSlots = 1)
        val reference = instance(module, observed.copy(limits = limits))
        val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(0) }
        for (mode in CheckpointMode.entries) {
            val candidate = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
            assertEquals(listOf(Value.I32(42)), candidate.invokeI32(1))
            val trap = assertFailsWith<ExecutionTrap> { candidate.invokeI32(0) }
            assertEquals(expected.kind, trap.kind)
            assertEquals(expected.guestStack, trap.guestStack)
            assertEquals(listOf(Value.I32(42)), candidate.invokeI32(-1))
        }
    }

    @Test
    fun recursiveParametersShareOneLocalBudgetAcrossPlannedAndOrdinaryFrames(): Unit = runBlocking {
        val module = recursive()
        for (limit in listOf(6, 7)) {
            val limits = ExecutionLimits(maxLocalStackSlots = limit)
            val reference = instance(module, observed.copy(limits = limits))
            val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(3, 1) }
            assertEquals(TrapKind.CALL_STACK_EXHAUSTED, expected.kind)
            assertEquals(3, expected.guestStack.size)
            for (mode in CheckpointMode.entries) {
                val fast = instance(module, StoreConfig(checkpointMode = mode, limits = limits))
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(3, 1) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertTrue(fast.store.code.registers.usedWords > 0)
                assertEquals(0, fast.store.stack.locals.size)
                assertEquals(listOf(Value.I32(6)), fast.invokeI32(2, 1))
            }
        }
    }

    @Test
    fun localBudgetIncludesDeclaredLocalsAndReleasesTailCalls(): Unit = runBlocking {
        assertFailsWith<IllegalArgumentException> { ExecutionLimits(maxLocalStackSlots = -1) }
        fun guest(limit: Int, call: Instr): Instance = instance(
            module(
                parameters = 1, locals = 2,
                body = listOf(
                    LocalGet(0),
                    If(
                        BlockType.Single(ValType.I32),
                        listOf(LocalGet(0), I32Const(1), Numeric(0x6b), call),
                        listOf(LocalGet(2)),
                    ),
                ),
            ),
            StoreConfig(limits = ExecutionLimits(maxLocalStackSlots = limit)),
        )
        val tooSmall = guest(2, Call(0))
        assertEquals(TrapKind.CALL_STACK_EXHAUSTED, assertFailsWith<ExecutionTrap> { tooSmall.invokeI32(0) }.kind)
        assertEquals(0, tooSmall.store.stack.locals.size)
        val ordinary = guest(5, Call(0))
        assertEquals(TrapKind.CALL_STACK_EXHAUSTED, assertFailsWith<ExecutionTrap> { ordinary.invokeI32(1) }.kind)
        assertEquals(listOf(Value.I32(0)), guest(6, Call(0)).invokeI32(1))
        assertEquals(listOf(Value.I32(0)), guest(3, Instr.Call(0, tail = true)).invokeI32(500))
        val none = instance(
            module(body = listOf(I32Const(42))),
            StoreConfig(limits = ExecutionLimits(maxLocalStackSlots = 0)),
        )
        assertEquals(listOf(Value.I32(42)), none.invokeI32())
    }
}
