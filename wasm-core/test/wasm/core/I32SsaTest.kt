package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.lowerScalarBody
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32SsaTest {
    private val i32 = BlockType.Single(ValType.I32)

    private fun Module.plan(): RegisterPlan =
        checkNotNull(planRegisterBody(0, functions.single().body, ControlKind.Function, null, false))
            .also { it.verifyStackMaps(this, 0) }

    private fun RegisterPlan.rows(op: Int) = sites.indices.filter { code[it * RegisterOp.WIDTH] and 255 == op }

    @Test
    fun theBackendChoosesWhichShortGraphsToCompile(): Unit = runBlocking {
        val short = module(parameters = 1, body = listOf(LocalGet(0), I32Const(24), Numeric(0x74)))
        val body = short.functions.single().body
        val graph = checkNotNull(short.lowerScalarBody(0, body, ControlKind.Function, null, false))
        assertEquals(0x74, graph.rows.first().opcode)
        assertTrue(graph.rows.first().leftName < 0)
        assertNull(short.planRegisterBody(0, body, ControlKind.Function, null, false))

        val helper = module(parameters = 1, body = body + listOf(I32Const(24), Numeric(0x75), Instr.Return))
        val code = helper.functions.single().body
        val chain = checkNotNull(helper.lowerScalarBody(0, code, ControlKind.Function, null, false))
        assertEquals(1, chain.rows[1].leftName)
        assertEquals(1, chain.rows[1].lastReads)
        val guest = instance(helper)
        for (x in listOf(128, 255, -256, 511)) {
            assertEquals(listOf(Value.I32(x.toByte().toInt())), guest.invokeI32(x))
        }
        val stats = guest.store.codeCacheStats()
        assertEquals(1, stats.registerPrograms)
        assertEquals(if (USE_REGISTER_SUPERINSTRUCTIONS) 1 else 0, stats.registerSuperinstructions)
        guest.store.cancel()
    }

    @Test
    fun aBlockBindsCopiesToTheSameValueUntilALocalChanges(): Unit = runBlocking {
        val program = module(parameters = 2, locals = 1, body = listOf(
            Loop(i32, buildList {
                repeat(32) {
                    add(LocalGet(0))
                    add(LocalSet(2))
                    add(LocalGet(2))
                    add(LocalSet(0))
                }
                add(LocalGet(0))
                add(LocalGet(1))
                add(LocalSet(0))
                add(LocalGet(0))
                add(Numeric(0x6b))
            }),
        ))
        val plan = program.plan()
        // Only the saved old value and the overwrite survive. Local 2 is dead at return.
        assertEquals(2, plan.rows(ScalarOp.MOVE).size)
        val guest = instance(program)
        val reference = instance(program, observed)
        assertEquals(listOf(Value.I32(38)), guest.invokeI32(41, 3))
        assertEquals(listOf(Value.I32(38)), reference.invokeI32(41, 3))
        assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
    }

    @Test
    fun aFaultingStoreRecoversAliasesAcrossALoadAndALongExpression() {
        val program = module(parameters = 2, pages = 1u, body = listOf(
            Loop(i32, buildList {
                repeat(5) { add(LocalGet(it % 2)) }
                add(LocalGet(1))
                add(Instr.Load(0x2d, 0, 0u))
                repeat(12) {
                    add(I32Const(1))
                    add(Numeric(0x6a))
                }
                add(Instr.Store(0x36, 0, 0u))
                repeat(3) { add(Numeric(0x6a)) }
            }),
        ))
        val guest = instance(program)
        val store = guest.store
        guest.memories.single().storeByte(3, 11)
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(-1), Value.I32(3)))
        val frame = store.stack.frames.last()
        val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertTrue(plan.rows(ScalarOp.MOVE).isEmpty())
        val site = plan.sites[plan.rows(ScalarOp.STORE).single()]
        assertEquals(listOf(0, 1, 0, 1, 0, 7), List(6) { plan.operand(site, it) })
        val before = store.meter.remaining
        assertFalse(plan.execute(store, frame))
        assertEquals(site.pc, frame.controls.last().pc)
        assertEquals(listOf(-1, 3, -1, 3, -1, 23).map(Value::I32), store.stack.values.toList())
        assertEquals(before - 1 - site.pc, store.meter.remaining)
        plan.code[site.recovery] = -1
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
        store.cancel()
    }

    @Test
    fun loopArgumentsOverlapOnlyOnTheTakenEdgeAndStayIntactAtAPause(): Unit = runBlocking {
        val loop = Loop(BlockType.TypeIndex(0), listOf(
            LocalSet(1), LocalSet(0), I32Const(77),
            LocalGet(0), LocalGet(1), Numeric(0x6a),
            LocalGet(1), I32Const(1), Numeric(0x6b), LocalTee(1),
            LocalGet(1), BrIf(0), Numeric(0x6a), Numeric(0x6a),
        ))
        val program = module(parameters = 2, body = listOf(LocalGet(0), LocalGet(1), loop))
        val invalid = program.plan()
        val branch = invalid.rows(ScalarOp.IF_TRUE).single() * RegisterOp.WIDTH
        invalid.code[branch] = invalid.code[branch] and ScalarOp.TRANSFER.inv()
        assertFailsWith<IllegalStateException> { invalid.verifyStackMaps(program, 0) }
        for (interval in listOf(1, 16, 18, 19, 127, 16384)) {
            val guest = instance(program, StoreConfig(checkpointInterval = interval))
            val reference = instance(program, observed.copy(checkpointInterval = interval))
            for (n in listOf(1, 2, 19)) {
                assertEquals(reference.invokeI32(3, n), guest.invokeI32(3, n))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
        }
        val guest = instance(program)
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(3), Value.I32(4)))
        val frame = store.stack.frames.last()
        val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        val pause = store.requestPause()
        try {
            val before = store.meter.remaining
            assertFalse(plan.execute(store, frame))
            val control = frame.controls.last()
            assertEquals(2, control.parameterCount)
            assertEquals(2, control.labelArity)
            assertEquals(1, control.resultCount)
            assertEquals(11, control.pc)
            assertEquals(before - 14, store.meter.remaining)
            assertEquals(listOf(77, 7, 3, 3).map(Value::I32), store.stack.values.toList())
            val snapshot = RuntimeStoreSnapshot(
                guest.captureRuntimeSnapshot(copyMemories = true), store.stack.values.toList(),
                store.stack.snapshotFrames(guest), null, store.fuel, store.meter.remaining,
            )
            val restored = instance(program)
            restored.store.restoreSnapshotState(restored, snapshot)
            assertEquals(listOf(Value.I32(90)), restored.resume())
        } finally {
            pause.resume()
            store.cancel()
        }
    }

    @Test
    fun eachTableTargetSelectsItsOwnPrefixAndTheSameArgument(): Unit = runBlocking {
        val program = module(parameters = 1, body = listOf(Loop(i32, listOf(
            Block(i32, listOf(
                I32Const(100),
                Block(i32, listOf(
                    I32Const(12), LocalGet(0), BrTable(intArrayOf(0, 1), 3),
                )),
                Numeric(0x6a),
            )),
            I32Const(1), Numeric(0x6a),
        ))))
        val invalid = program.plan()
        val table = invalid.rows(ScalarOp.TABLE).single() * RegisterOp.WIDTH
        val transfers = invalid.code[table + 2] + 3
        invalid.code[transfers + 2] = 0 // The default targets the function and drops the prefix.
        assertFailsWith<IllegalStateException> { invalid.verifyStackMaps(program, 0) }
        for (mode in CheckpointMode.entries) {
            val guest = instance(program, StoreConfig(checkpointMode = mode))
            val reference = instance(program, observed)
            for ((input, expected) in listOf(0 to 113, 1 to 13, -1 to 12, 2 to 12)) {
                assertEquals(listOf(Value.I32(expected)), guest.invokeI32(input))
                assertEquals(listOf(Value.I32(expected)), reference.invokeI32(input))
                if (mode == CheckpointMode.Enabled) {
                    assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
                }
            }
        }
    }

    @Test
    fun aFunctionLabelCanDiscardAnIntermediateOperand(): Unit = runBlocking {
        val program = module(parameters = 1, body = listOf(
            I32Const(10), Loop(i32, listOf(I32Const(11), I32Const(12), LocalGet(0), BrIf(1), Br(1))),
            Numeric(0x6a),
        ))
        program.plan()
        val guest = instance(program)
        val reference = instance(program, observed)
        for (n in listOf(0, -1)) {
            assertEquals(listOf(Value.I32(12)), guest.invokeI32(n))
            assertEquals(listOf(Value.I32(12)), reference.invokeI32(n))
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }
    }

    @Test
    fun aForwardBranchKeepsTheUnionOfBothSuccessorsAndDropsUnobservedWrites(): Unit = runBlocking {
        val program = module(parameters = 2, locals = 3, body = listOf(Loop(i32, listOf(
            I32Const(99), LocalSet(2),
            LocalGet(0), I32Const(3), Numeric(0x6c), LocalSet(3),
            LocalGet(0), I32Const(7), Numeric(0x6a), LocalSet(4),
            Block(BlockType.Empty, listOf(
                LocalGet(1), BrIf(0),
                LocalGet(4), LocalSet(3),
            )),
            LocalGet(3),
        ))))
        val plan = program.plan()
        assertTrue(plan.rows(ScalarOp.CONST).isEmpty())
        assertEquals(1, plan.rows(0x6c).size)
        assertEquals(1, plan.rows(0x6a).size)
        for (condition in listOf(0, 1)) {
            val guest = instance(program)
            val reference = instance(program, observed)
            val result = guest.invokeI32(17, condition)
            assertEquals(listOf(Value.I32(if (condition == 0) 24 else 51)), result)
            assertEquals(reference.invokeI32(17, condition), result)
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            guest.store.cancel()
            reference.store.cancel()
        }
    }

    @Test
    fun onlyDefinitionsSharedByAllPredecessorsAreAvailableAtAJoin(): Unit = runBlocking {
        fun program(overwrite: Boolean) = module(parameters = 2, locals = 1, body = listOf(Loop(i32, listOf(
            LocalGet(0), LocalSet(2), LocalGet(1),
            If(BlockType.Empty, listOf(if (overwrite) I32Const(8) else LocalGet(0), LocalSet(2)), emptyList()),
            LocalGet(2), LocalSet(0), LocalGet(0),
        ))))
        val shared = program(false)
        val changed = program(true)
        // The shared definition can return directly from local 0, even across the if.
        assertTrue(shared.plan().rows(ScalarOp.MOVE).isEmpty())
        assertEquals(2, changed.plan().rows(ScalarOp.MOVE).size)
        for (body in listOf(shared, changed)) {
            val guest = instance(body)
            val reference = instance(body, observed)
            for (condition in listOf(0, 1)) {
                assertEquals(reference.invokeI32(42, condition), guest.invokeI32(42, condition))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
        }
    }

    @Test
    fun loopHeadersKeepConstantsExceptWhereABackedgeCanOverwriteThem(): Unit = runBlocking {
        fun program(mutable: Boolean): Module {
            val loop = Loop(BlockType.Empty, buildList {
                addAll(listOf(LocalGet(0), LocalGet(2), Numeric(0x6c), LocalSet(0)))
                addAll(listOf(LocalGet(1), I32Const(1), Numeric(0x6b), LocalTee(1), Numeric(0x45), BrIf(1)))
                addAll(listOf(LocalGet(1), I32Const(1), Numeric(0x71), BrIf(0)))
                if (mutable) addAll(listOf(LocalGet(2), I32Const(2), Numeric(0x6a), LocalSet(2)))
                add(Br(0))
            })
            return module(parameters = 2, locals = 1, body = listOf(
                I32Const(7), LocalSet(2), Block(BlockType.Empty, listOf(loop)), LocalGet(0),
            ))
        }
        for (mutable in listOf(false, true)) {
            val program = program(mutable)
            val plan = program.plan()
            val multiply = plan.rows(0x6c).single() * RegisterOp.WIDTH
            assertEquals(!mutable, plan.code[multiply] and ScalarOp.IMMEDIATE != 0)
            if (!mutable) assertEquals(7, plan.code[multiply + 2])
            val guest = instance(program)
            val reference = instance(program, observed)
            for (count in 1..16) {
                assertEquals(reference.invokeI32(23, count), guest.invokeI32(23, count))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
        }
    }

    @Test
    fun integerIdentitiesAndKnownSelectsReuseDefinitionsButStillEvaluateBothInputs(): Unit = runBlocking {
        val identities = listOf(
            0x6a to 0, 0x6b to 0, 0x6c to 1, 0x71 to -1, 0x72 to 0, 0x73 to 0,
            0x74 to -32, 0x75 to 32, 0x76 to 64, 0x77 to Int.MIN_VALUE, 0x78 to 0,
        )
        val body = module(parameters = 1, body = listOf(Loop(i32, buildList {
            add(LocalGet(0))
            for ((opcode, constant) in identities) {
                add(I32Const(constant))
                add(Numeric(opcode))
            }
            addAll(listOf(LocalGet(0), LocalGet(0), Instr.Select))
            addAll(listOf(I32Const(13), I32Const(1), Instr.Select))
        })))
        val plan = body.plan()
        assertTrue(plan.rows(ScalarOp.SELECT).isEmpty())
        assertTrue(identities.all { plan.rows(it.first).isEmpty() })
        val guest = instance(body)
        val reference = instance(body, observed)
        for (value in listOf(Int.MIN_VALUE, -1, 0, 17, Int.MAX_VALUE)) {
            assertEquals(reference.invokeI32(value), guest.invokeI32(value))
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }

        val effects = module(parameters = 2, pages = 1u, body = listOf(Loop(i32, listOf(
            LocalGet(0), Instr.Load(0x28, 0, 0u), I32Const(0), Numeric(0x6c),
            I32Const(1), LocalGet(1), Numeric(0x6d), I32Const(1), Instr.Select,
        ))))
        val folded = effects.plan()
        assertTrue(folded.rows(0x6c).isEmpty())
        assertTrue(folded.rows(ScalarOp.SELECT).isEmpty())
        val fast = instance(effects)
        val scalar = instance(effects, observed)
        assertEquals(listOf(Value.I32(0)), fast.invokeI32(0, 1))
        for ((addr, divisor) in listOf(-1 to 0, 0 to 0)) {
            val expected = assertFailsWith<ExecutionTrap> { scalar.invokeI32(addr, divisor) }
            val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(addr, divisor) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
        }
    }

    @Test
    fun independentRotationsCanShareADispatchOnlyWithAPureConsumer(): Unit = runBlocking {
        val consumers = listOf(0x48, 0x6a, 0x6b, 0x6c, 0x6d, 0x71, 0x72, 0x73)
        for (left in 0x77..0x78) for (right in 0x77..0x78) for (op in consumers) {
            val program = module(parameters = 2, body = listOf(Loop(i32, listOf(
                LocalGet(0), I32Const(-33), Numeric(left), LocalGet(1), I32Const(71), Numeric(right), Numeric(op),
            ))))
            val plan = program.plan()
            assertEquals(if (op == 0x6d) 0 else 1, plan.rows(RegisterOp.ROTATE_PAIR).size)
            assertEquals(3, plan.peak)
            val guest = instance(program)
            val reference = instance(program, observed)
            for (value in listOf(Int.MIN_VALUE, -1, 0x10203040)) {
                assertEquals(reference.invokeI32(value, 73), guest.invokeI32(value, 73))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
            if (op == 0x6d) {
                val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(1, 0) }
                val actual = assertFailsWith<ExecutionTrap> { guest.invokeI32(1, 0) }
                assertEquals(expected.guestStack, actual.guestStack)
            }
        }
    }

    @Test
    fun aLeftLiteralCanUseTheImmediateSlotWithoutReversingTheComparison(): Unit = runBlocking {
        for (opcode in 0x46..0x4f) for (branch in listOf(false, true)) {
            val body = module(parameters = 1, body = listOf(Loop(i32, buildList {
                add(I32Const(-2))
                add(LocalGet(0))
                add(Numeric(opcode))
                if (branch) add(If(i32, listOf(I32Const(1)), listOf(I32Const(0))))
            })))
            val plan = body.plan()
            val word = plan.code[0]
            assertTrue(word and ScalarOp.IMMEDIATE != 0)
            assertEquals(-2, plan.code[2])
            val guest = instance(body)
            val reference = instance(body, observed)
            for (x in listOf(Int.MIN_VALUE, -3, -2, -1, 0, Int.MAX_VALUE)) {
                assertEquals(reference.invokeI32(x), guest.invokeI32(x), "opcode=$opcode branch=$branch x=$x")
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
            reference.store.cancel()
            guest.store.cancel()
        }
    }

    @Test
    fun repeatedArithmeticUsesTheSameDefinitionOnlyWhileItsInputsAndResultAreLive(): Unit = runBlocking {
        fun program(write: List<Instr>, first: Int) = module(parameters = 2, locals = 1, body = listOf(
            Loop(i32, listOf(LocalGet(0), LocalGet(1), Numeric(0x6c), LocalSet(2), LocalGet(2)) +
                write + listOf(LocalGet(2), LocalGet(first), LocalGet(1 - first), Numeric(0x6c), Numeric(0x6a), Numeric(0x6a))),
        ))
        val changes = listOf(emptyList(), listOf(LocalGet(1), LocalSet(0)), listOf(LocalGet(1), LocalSet(2)))
        for (write in changes) for (first in 0..1) {
            val body = program(write, first)
            assertEquals(if (write.isEmpty()) 1 else 2, body.plan().rows(0x6c).size)
            val guest = instance(body)
            val reference = instance(body, observed)
            for (x in listOf(Int.MIN_VALUE, 19, -1)) {
                assertEquals(reference.invokeI32(x, 7), guest.invokeI32(x, 7))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
            reference.store.cancel()
            guest.store.cancel()
        }
    }

    @Test
    fun droppedExpressionsKeepSourceCostsAndAllPotentialFaults(): Unit = runBlocking {
        val program = module(parameters = 2, pages = 1u, body = listOf(Loop(i32, listOf(
            Instr.Nop, LocalGet(0), I32Const(3), Numeric(0x6c), Instr.Drop(),
            LocalGet(0), Instr.Load(0x28, 0, 0u), Instr.Drop(),
            I32Const(12), LocalGet(1), Numeric(0x6d), Instr.Drop(),
            I32Const(42),
        ))))
        val plan = program.plan()
        assertTrue(plan.rows(0x6c).isEmpty())
        assertTrue(plan.rows(ScalarOp.SKIP).isEmpty())
        assertEquals(1, plan.rows(ScalarOp.LOAD).size)
        assertEquals(1, plan.rows(ScalarOp.CHECKED).size)
        val guest = instance(program)
        val reference = instance(program, observed)
        assertEquals(reference.invokeI32(1, 2), guest.invokeI32(1, 2))
        assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        for ((addr, divisor) in listOf(-1 to 0, 0 to 0)) {
            val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(addr, divisor) }
            val actual = assertFailsWith<ExecutionTrap> { guest.invokeI32(addr, divisor) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
        }
    }

    @Test
    fun constantAndRegisterUnaryOperationsMatchTheScalarInterpreter(): Unit = runBlocking {
        val ops = listOf(0x45, 0x67, 0x68, 0x69, 0xc0, 0xc1)
        for (op in ops) for (value in listOf(Int.MIN_VALUE, -1, 0, 0x80, 0x8000, Int.MAX_VALUE)) {
            val program = module(parameters = 1, body = listOf(Loop(i32, listOf(
                I32Const(value), I32Const(7), Numeric(0x6c), I32Const(33), Numeric(0x77), Numeric(op),
                LocalGet(0), Numeric(op), Numeric(0x6b),
            ))))
            val plan = program.plan()
            assertEquals(1, plan.rows(ScalarOp.CONST).size)
            assertEquals(1, plan.rows(ScalarOp.UNARY).size)
            assertTrue(plan.rows(0x6c).isEmpty() && plan.rows(0x77).isEmpty())
            val guest = instance(program)
            val reference = instance(program, observed)
            assertEquals(reference.invokeI32(value), guest.invokeI32(value))
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }
    }

    @Test
    fun bothIfArmsTakeTheOriginalParametersAboveTheSamePrefix(): Unit = runBlocking {
        val program = module(parameters = 2, body = listOf(
            I32Const(11), LocalGet(0), I32Const(5), LocalGet(1),
            If(BlockType.TypeIndex(0), listOf(Numeric(0x6a)), listOf(Numeric(0x6b))),
            Loop(i32, listOf(I32Const(2))), Numeric(0x6c), Numeric(0x6a),
        ))
        program.plan()
        val guest = instance(program)
        val reference = instance(program, observed)
        for (input in listOf(-1, 0, 1)) {
            assertEquals(reference.invokeI32(7, input), guest.invokeI32(7, input))
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }
    }

    @Test
    fun leafReturnsPreserveZeroOrMultipleResultsAndDropExtraOperands(): Unit = runBlocking {
        for (count in listOf(0, 2, 4)) for (explicit in listOf(false, true)) {
            val program = validatedModule {
                types += FuncType(listOf(ValType.I32, ValType.I32), List(count) { ValType.I32 })
                functions += Function(0, emptyList(), buildList {
                    add(Loop(BlockType.Empty, listOf(LocalGet(0), LocalGet(1), Numeric(0x6a), LocalSet(0))))
                    if (explicit) add(I32Const(-1))
                    repeat(count) { add(LocalGet(it % 2)) }
                    if (explicit) add(Instr.Return)
                })
            }
            program.plan()
            val guest = instance(program)
            val reference = instance(program, observed)
            val arguments = listOf(Value.I32(11), Value.I32(7))
            assertEquals(reference.invokeFunction(0, arguments), guest.invokeFunction(0, arguments))
            assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
        }
    }

    @Test
    fun aStepBackedgePublishesTheUpdatedCounterBeforeTestingEitherPolarity(): Unit = runBlocking {
        for (inverted in listOf(false, true)) {
            val program = module(parameters = 1, body = listOf(
                Loop(BlockType.Empty, buildList {
                    addAll(listOf(LocalGet(0), I32Const(1), Numeric(0x6b), LocalTee(0)))
                    if (inverted) add(Numeric(0x45))
                    add(BrIf(0))
                }),
                LocalGet(0),
            ))
            val input = if (inverted) 1 else 9
            val guest = instance(program)
            val store = guest.store
            guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(input)))
            val frame = store.stack.frames.last()
            val plan = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
            assertEquals(1, plan.rows(RegisterOp.STEP).size)
            assertTrue(plan.rows(ScalarOp.UNARY).isEmpty())
            val pause = store.requestPause()
            try {
                val before = store.meter.remaining
                assertFalse(plan.execute(store, frame))
                assertEquals(4, frame.controls.last().pc)
                assertEquals(before - 5, store.meter.remaining)
                assertEquals(listOf(Value.I32(input - 1)), store.stack.locals.toList())
                assertEquals(listOf(Value.I32(input - 1)), store.stack.values.toList())
            } finally {
                pause.resume()
                store.cancel()
            }
        }
    }
}
