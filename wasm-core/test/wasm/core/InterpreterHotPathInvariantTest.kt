package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.freezeInstructions
import io.heapy.kwasm.ir.Fusion
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class InterpreterHotPathInvariantTest {
    @Test
    fun signedI32ImmediateRoundTripsThroughIrExecution(): Unit = runBlocking {
        val body = listOf<Instr>(I32Const(Int.MIN_VALUE))
        val store = Store()
        val module = moduleReturning(body)
        val instance = Instance(store, module, ResolvedImports())
        val storedBody = module.functions.single().body

        val hotCode = store.code.planFor(storedBody)
        val ir = assertNotNull(hotCode.ir)
        assertEquals(Int.MIN_VALUE, ir[0].immediate)
        assertEquals(listOf(Value.I32(Int.MIN_VALUE)), instance.invoke("value"))
    }

    @Test
    fun hotCodeCacheUsesBodyIdentityAndKeepsArraysAligned() {
        val body = freezeInstructions(plannedExpressionBody())
        val equalBody = freezeInstructions(plannedExpressionBody())
        assertEquals(body, equalBody)
        assertTrue(body !== equalBody)

        val store = Store()
        val first = store.code.planFor(body)
        val cached = store.code.planFor(body)
        val equalButDistinct = store.code.planFor(equalBody)
        val firstAfterOtherBody = store.code.planFor(body)

        assertTrue(first === cached)
        assertTrue(first !== equalButDistinct)
        assertTrue(first === firstAfterOtherBody)
        val firstIr = assertNotNull(first.ir)
        val secondIr = assertNotNull(equalButDistinct.ir)
        assertTrue(first.id !== equalButDistinct.id)
        body.indices.forEach { assertEquals(firstIr[it], secondIr[it]) }
        assertContentEquals(first.fusions, equalButDistinct.fusions)
        assertHotCodeIsAligned(body, first)
        assertHotCodeIsAligned(equalBody, equalButDistinct)
    }

    @Test
    fun frozenBodyPlanCacheSurvivesAlternationAndAnotherStore() {
        val first = moduleReturning(listOf(I32Const(1))).functions.single().body
        val second = moduleReturning(listOf(I32Const(2))).functions.single().body
        assertTrue(first is FrozenInstructions)

        val store = Store()
        val firstCode = store.code.planFor(first)
        val secondCode = store.code.planFor(second)

        assertSame(firstCode, store.code.planFor(first))
        assertSame(secondCode, store.code.planFor(second))

        val other = Store()
        assertTrue(other.code.planFor(first) !== firstCode)
        assertSame(firstCode, store.code.planFor(first))
    }

    @Test
    fun bodyOrdinalsAreDenseAcrossFunctionsAndDistinctEmptyArms() {
        val module = validatedModule {
            types += FuncType(emptyList(), emptyList())
            repeat(2) {
                functions += Function(0, emptyList(), listOf(
                    I32Const(1), Instr.If(BlockType.Empty, emptyList(), emptyList()),
                ))
            }
        }
        val bodies = module.functions.flatMap { function ->
            val branch = function.body.last() as Instr.If
            listOf(function.body, branch.thenBody, branch.elseBody)
        }.map { (it as FrozenInstructions).id }
        assertEquals((0..5).toList(), bodies.map { it.ordinal })
        assertEquals(6, bodies.toSet().size)
    }

    @Test
    fun planCapacityBoundsBothObjectsAndBytesAndPreservesEarlierEntries() {
        val planner = ExecutionCode(maxInstructions = 3, maxBodies = 2)
        val body = freezeInstructions(listOf(I32Const(7)))
        val first = planner.planFor(body)
        assertSame(EMPTY_BODY_PLAN, planner.planFor(freezeInstructions(List(3) { Instr.Nop })))
        planner.planFor(freezeInstructions(listOf(Instr.Nop)))
        assertSame(EMPTY_BODY_PLAN, planner.planFor(freezeInstructions(body)))
        assertSame(first, planner.planFor(body))
        assertEquals(2, planner.plannedBodies)
        assertEquals(2, planner.plannedInstructions)
        assertEquals(2, planner.irBodies)
        assertEquals(2, planner.irInstructions)
        assertEquals(0, planner.fusionBytes)
    }

    @Test
    fun foldedPagesVerifyIdentityOnHighAndLowHitsAndOnCollisions() {
        val bodies = FrozenInstructions.Builder()
        val low = bodies.freeze(listOf(I32Const(1)))
        repeat(MAX_PLANNED_BODIES_PER_STORE - 1) { bodies.freeze(emptyList()) }
        val high = bodies.freeze(listOf(I32Const(2)))
        val high2 = bodies.freeze(listOf(I32Const(3)))
        val other = FrozenInstructions.Builder().freeze(listOf(I32Const(4)))
        for (fold in listOf(false, true)) {
            val code = ExecutionCode(maxBodies = 4)
            if (fold) code.foldPages()
            val order = listOf(high, other, low, high2)
            val plans = order.map { code.planFor(it) }
            assertEquals(if (fold) 2 else 3, code.stats().overflowBodies)
            for (i in order.indices.reversed()) {
                assertSame(plans[i], code.planFor(order[i]))
                assertSame(order[i].id, plans[i].id)
            }
            kotlin.test.assertFailsWith<IllegalStateException> { code.foldPages() }
        }
    }

    @Test
    fun planPagesDoNotConfuseModuleOrdinalsOrAllocateFromSparseSourceIds() {
        val bodies = FrozenInstructions.Builder()
        val low = bodies.freeze(listOf(I32Const(1)))
        val collision = FrozenInstructions.Builder().freeze(listOf(I32Const(2)))
        repeat(MAX_PLANNED_BODIES_PER_STORE) { bodies.freeze(emptyList()) }
        val high = bodies.freeze(listOf(I32Const(3)))
        val code = ExecutionCode(maxBodies = 3)
        val plans = listOf(low, collision, high).map { code.planFor(it) }
        assertEquals(3, code.stats().plannedBodies)
        repeat(2) {
            for ((index, body) in listOf(low, collision, high).withIndex()) {
                val plan = code.planFor(body)
                assertSame(plans[index], plan)
                assertSame(body.id, plan.id)
                assertEquals(index + 1, plan.ir!![0].immediate)
            }
        }
    }

    @Test
    fun exhaustedPlanBudgetStillExecutesWithAndWithoutCheckpoints(): Unit = runBlocking {
        val module = moduleReturning(listOf(I32Const(40), I32Const(2), Numeric(0x6a)))
        for (mode in CheckpointMode.entries) {
            val store = Store(StoreConfig(checkpointMode = mode, checkpointInterval = 1))
            val bodies = FrozenInstructions.Builder()
            repeat(MAX_PLANNED_BODIES_PER_STORE) { store.code.planFor(bodies.freeze(listOf(Instr.Nop))) }
            assertSame(EMPTY_BODY_PLAN, store.code.planFor(module.functions.single().body))
            val guest = Instance(store, module, ResolvedImports())
            assertEquals(listOf(Value.I32(42)), guest.invoke("value"))
        }
    }

    @Test
    fun sharingAModuleAcrossConcurrentStoresKeepsPlansLocal(): Unit = runBlocking {
        val module = moduleReturning(listOf(I32Const(40), I32Const(2), Numeric(0x6a)))
        val body = module.functions.single().body
        val plans = List(4) {
            async(Dispatchers.Default) {
                val guest = Instance(module)
                val plan = guest.store.code.planFor(body)
                repeat(100) {
                    assertEquals(listOf(Value.I32(42)), guest.invoke("value"))
                    assertSame(plan, guest.store.code.planFor(body))
                }
                plan
            }
        }
        assertEquals(4, plans.map { it.await() }.toSet().size)
    }

    @Test
    fun irBudgetRejectsOverflowWithoutOvercommitting() {
        val budget = IrBudget(maxInstructions = 3, maxBodies = 2)

        assertTrue(budget.tryReserve(2))
        assertEquals(2, budget.usedInstructions)
        assertEquals(1, budget.usedBodies)
        assertFalse(budget.tryReserve(2))
        assertEquals(2, budget.usedInstructions)
        assertTrue(budget.tryReserve(1))
        assertEquals(3, budget.usedInstructions)
        assertEquals(2, budget.usedBodies)
        assertFalse(budget.tryReserve(0))
        assertFalse(budget.tryReserve(1))
    }

    @Test
    fun storeStopsLoweringAfterItsInstructionBudgetIsExhausted() {
        val store = Store()
        repeat(MAX_IR_INSTRUCTIONS_PER_STORE / MAX_IR_BODY_INSTRUCTIONS) {
            val body = List<Instr>(MAX_IR_BODY_INSTRUCTIONS) { I32Const(it) }
            assertNotNull(store.code.planFor(freezeInstructions(body)).ir)
        }
        val overflowBody = List<Instr>(MAX_IR_BODY_INSTRUCTIONS) { I32Const(it) }

        assertNull(store.code.planFor(freezeInstructions(overflowBody)).ir)
    }

    @Test
    fun oversizedHotBodyFallsBackToInstructions(): Unit = runBlocking {
        val body = buildList(MAX_IR_BODY_INSTRUCTIONS + 1) {
            repeat(MAX_IR_BODY_INSTRUCTIONS / 2) {
                add(I32Const(0))
                add(Instr.Drop())
            }
            add(I32Const(7))
        }
        val module = moduleReturning(body)
        val storedBody = module.functions.single().body

        for (mode in CheckpointMode.entries) {
            val store = Store(StoreConfig(checkpointMode = mode))
            assertNull(store.code.planFor(storedBody).ir)
            assertEquals(
                listOf(Value.I32(7)),
                Instance(store, module, ResolvedImports()).invoke("value"),
            )
        }
    }

    @Test
    fun nopsKeepTheirSourcePcsAndEachConsumeOneUnitOfFuel(): Unit = runBlocking {
        val module = moduleReturning(listOf(I32Const(7)) + List(79) { Instr.Nop })
        val body = module.functions.single().body
        val store = Store(StoreConfig(fuelEnabled = true, initialFuel = 80, checkpointInterval = 7))
        val ir = assertNotNull(store.code.planFor(body).ir)
        assertEquals(80, ir.size)
        assertEquals(0x01, ir[79].opcode)
        assertEquals(listOf(Value.I32(7)), Instance(store, module, ResolvedImports()).invoke("value"))
        assertEquals(0L, store.fuel)
    }

    @Test
    fun plannerFusesTheFixtureComparisonBranchShapesOnly() {
        val fibShape = listOf<Instr>(
            LocalGet(0),
            I32Const(2),
            Numeric(0x48),
            BrIf(0),
        )
        val loopLimitShape = listOf<Instr>(
            LocalGet(0),
            LocalGet(1),
            Numeric(0x4F),
            BrIf(1),
        )
        val arithmeticShape = listOf<Instr>(
            LocalGet(0),
            I32Const(2),
            Numeric(0x6A),
            BrIf(0),
        )

        assertEquals(
            Fusion.encode(Fusion.COMPARE_BRANCH, 4),
            Store().code.planFor(freezeInstructions(fibShape)).fusions!!.first(),
        )
        assertEquals(
            Fusion.encode(Fusion.COMPARE_BRANCH, 4),
            Store().code.planFor(freezeInstructions(loopLimitShape)).fusions!!.first(),
        )
        assertEquals(
            Fusion.encode(Fusion.PAIR, 3),
            Store().code.planFor(freezeInstructions(arithmeticShape)).fusions!!.first(),
        )
    }

    @Test
    fun plannerFusesCounterUpdateWithItsBackedge() {
        val updateAndBackedge = listOf<Instr>(
            LocalGet(0),
            I32Const(1),
            Numeric(0x6A),
            LocalSet(0),
            Br(0),
        )
        val updateWithoutBackedge = updateAndBackedge.dropLast(1)

        assertEquals(
            Fusion.encode(Fusion.UPDATE_BRANCH, 5),
            Store().code.planFor(freezeInstructions(updateAndBackedge)).fusions!!.first(),
        )
        assertEquals(
            Fusion.encode(Fusion.PAIR_SET, 4),
            Store().code.planFor(freezeInstructions(updateWithoutBackedge)).fusions!!.first(),
        )
    }

    @Test
    fun fusedCounterBackedgeMatchesFallbackStateAcrossCheckpointModes(): Unit = runBlocking {
        val module = counterBackedgeModule()
        for (mode in CheckpointMode.entries) {
            val fused = invokeCounterBackedge(module, mode, fused = true)
            val fallback = invokeCounterBackedge(module, mode, fused = false)

            assertEquals(fallback, fused, mode.toString())
            assertEquals(Value.I32(4), fused.result)
        }
    }

    @Test
    fun fusedCounterBackedgePreservesPauseResume(): Unit = runBlocking {
        val module = counterBackedgeModule()

        assertEquals(
            invokeCounterBackedgeWithPause(module, fused = false),
            invokeCounterBackedgeWithPause(module, fused = true),
        )
    }

    @Test
    fun fusedCompareBranchMatchesFallbackResultsAndCheckpointLocations(): Unit = runBlocking {
        for (localLimit in listOf(false, true)) {
            val module = compareBranchModule(localLimit)
            for (mode in CheckpointMode.entries) {
                for (argument in listOf(1, 2)) {
                    val arguments = buildList {
                        add(Value.I32(argument))
                        if (localLimit) add(Value.I32(2))
                    }
                    val fused = invokeCompareBranch(module, mode, arguments, fused = true)
                    val fallback = invokeCompareBranch(module, mode, arguments, fused = false)

                    assertEquals(
                        fallback,
                        fused,
                        "$mode localLimit=$localLimit argument=$argument",
                    )
                    assertEquals(
                        if (argument < 2) Value.I32(42) else Value.I32(100),
                        fused.result,
                    )
                    assertEquals(
                        if (mode == CheckpointMode.Enabled) {
                            listOf(0 to 0, 0 to if (argument < 2) 1 else 5)
                        } else {
                            emptyList()
                        },
                        fused.checkpoints,
                    )
                }
            }
        }
    }

    @Test
    fun takenLoopCompareBranchFallsBackAndPreservesPauseResume(): Unit = runBlocking {
        val module = loopCompareBranchModule()
        val fused = invokeLoopCompareBranchWithPause(module, fused = true)
        val fallback = invokeLoopCompareBranchWithPause(module, fused = false)

        assertEquals(fallback, fused)
        assertEquals(Value.I32(2), fused.result)
        assertEquals(listOf(0 to 0, 0 to 0), fused.checkpoints)
    }

    @Test
    fun takenBlockCompareBranchDoesNotObserveAPendingPause(): Unit = runBlocking {
        val module = importedCompareBranchModule()
        val fused = invokeImportedCompareBranchWithPendingPause(module, fused = true)
        val fallback = invokeImportedCompareBranchWithPendingPause(module, fused = false)

        assertEquals(fallback, fused)
        assertEquals(Value.I32(42), fused.result)
        assertEquals(listOf(1 to 0, 1 to 0), fused.checkpoints)
        assertEquals(StoreStatus.Idle, fused.status)
        assertTrue(fused.pausePending)
    }

    @Test
    fun fusedCompareBranchPreservesTheFallbackPeakStackTrap(): Unit = runBlocking {
        val module = compareBranchModule()

        for (mode in CheckpointMode.entries) {
            val fused = compareBranchTrap(module, mode, fused = true)
            val fallback = compareBranchTrap(module, mode, fused = false)

            assertEquals(TrapKind.STACK_EXHAUSTED, fused)
            assertEquals(fallback, fused, mode.toString())
        }
    }

    @Test
    fun fusedFunctionBranchPublishesCountdownBeforeCallFinishedListener(): Unit = runBlocking {
        assertFusedFunctionBranchListenerState(listenerThrows = false)
    }

    @Test
    fun fusedFunctionBranchPublishesCountdownBeforeThrowingListener(): Unit = runBlocking {
        assertFusedFunctionBranchListenerState(listenerThrows = true)
    }

    @Test
    fun fusedBranchOutcomePreservesMalformedSignedDepths(): Unit = runBlocking {
        for (mode in CheckpointMode.entries) {
            for (depth in listOf(Int.MIN_VALUE, -2, -1, 1, Int.MAX_VALUE)) {
                val module = unvalidatedFusedFunctionBranchModule(depth)
                val store = Store(StoreConfig(checkpointMode = mode))
                assertEquals(
                    Fusion.encode(Fusion.COMPARE_BRANCH, 4),
                    store.code.planFor(module.functions.single().body).fusions!!.first(),
                )

                val trap = assertFailsWith<ExecutionTrap> {
                    Instance(store, module, ResolvedImports())
                        .invoke("branch", listOf(Value.I32(0)))
                }

                assertEquals(TrapKind.UNREACHABLE_PARENT, trap.kind)
                assertEquals(3, trap.guestStack.single().instructionIndex)
                assertTrue(
                    trap.message.orEmpty().contains("invalid branch depth $depth"),
                    "$mode depth=$depth message=${trap.message}",
                )
            }
        }
    }

    @Test
    fun reusedControlReplacesBodyAndItsHotCode() {
        val firstBody = freezeInstructions(listOf(I32Const(1)))
        val secondBody = freezeInstructions(plannedExpressionBody())
        val store = Store()
        val firstControl = store.stack.acquireControl(
            kind = ControlKind.Function,
            body = firstBody,
            pc = 0,
            stackBase = 0,
            parameterCount = 0,
            resultCount = 1,
            labelArity = 1,
        )
        val instance = Instance(store, moduleReturning(firstBody), ResolvedImports())
        val frame = store.stack.acquireFrame(
            instance = instance,
            functionIndex = 0,
            type = FuncType(emptyList(), listOf(ValType.I32)),
            localsBase = 0,
            localCount = 0,
            stackBase = 0,
            root = firstControl,
        )
        store.stack.releaseLastControl(frame)

        val reused = store.stack.acquireControl(
            kind = ControlKind.Block,
            body = secondBody,
            pc = 2,
            stackBase = 3,
            parameterCount = 1,
            resultCount = 1,
            labelArity = 1,
        )

        assertTrue(reused === firstControl)
        assertTrue(reused.body === secondBody)
        assertTrue(reused.bodyPlan === store.code.planFor(secondBody))
        assertEquals(ControlKind.Block, reused.kind)
        assertEquals(2, reused.pc)
        assertEquals(3, reused.stackBase)
        assertHotCodeIsAligned(secondBody, reused.bodyPlan)
    }

    @Test
    fun typedAndGenericNumericStackPathsPreserveRawValues() {
        val f32NaNBits = 0xFFC12345u.toInt()
        val f64NaNBits = 0xFFF8123456789ABCuL.toLong()
        val negativeZeroF32Bits = Int.MIN_VALUE
        val negativeZeroF64Bits = Long.MIN_VALUE

        val typed = RuntimeValueStack(initialCapacity = 0)
        typed.addLastI32(Int.MIN_VALUE)
        typed.addLastI32(Int.MAX_VALUE)
        typed.addLastI64(Long.MIN_VALUE)
        typed.addLastI64(Long.MAX_VALUE)
        typed.addLastF32(Float.fromBits(f32NaNBits))
        typed.addLastF32(Float.fromBits(negativeZeroF32Bits))
        typed.addLastF64(Double.fromBits(f64NaNBits))
        typed.addLastF64(Double.fromBits(negativeZeroF64Bits))

        assertEquals(
            negativeZeroF64Bits,
            (typed.removeLast() as Value.F64).v.toRawBits(),
        )
        assertEquals(f64NaNBits, (typed.removeLast() as Value.F64).v.toRawBits())
        assertEquals(
            negativeZeroF32Bits,
            (typed.removeLast() as Value.F32).v.toRawBits(),
        )
        assertEquals(f32NaNBits, (typed.removeLast() as Value.F32).v.toRawBits())
        assertEquals(Value.I64(Long.MAX_VALUE), typed.removeLast())
        assertEquals(Value.I64(Long.MIN_VALUE), typed.removeLast())
        assertEquals(Value.I32(Int.MAX_VALUE), typed.removeLast())
        assertEquals(Value.I32(Int.MIN_VALUE), typed.removeLast())

        val generic = RuntimeValueStack(initialCapacity = 0)
        generic.addLast(Value.I32(Int.MIN_VALUE))
        generic.addLast(Value.I32(Int.MAX_VALUE))
        generic.addLast(Value.I64(Long.MIN_VALUE))
        generic.addLast(Value.I64(Long.MAX_VALUE))
        generic.addLast(Value.F32(Float.fromBits(f32NaNBits)))
        generic.addLast(Value.F32(Float.fromBits(negativeZeroF32Bits)))
        generic.addLast(Value.F64(Double.fromBits(f64NaNBits)))
        generic.addLast(Value.F64(Double.fromBits(negativeZeroF64Bits)))

        assertEquals(negativeZeroF64Bits, generic.removeLastF64().toRawBits())
        assertEquals(f64NaNBits, generic.removeLastF64().toRawBits())
        assertEquals(negativeZeroF32Bits, generic.removeLastF32().toRawBits())
        assertEquals(f32NaNBits, generic.removeLastF32().toRawBits())
        assertEquals(Long.MAX_VALUE, generic.removeLastI64())
        assertEquals(Long.MIN_VALUE, generic.removeLastI64())
        assertEquals(Int.MAX_VALUE, generic.removeLastI32())
        assertEquals(Int.MIN_VALUE, generic.removeLastI32())
    }

    @Test
    fun localProgramCounterTracksLoopBackedges(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            functions += Function(
                typeIndex = 0,
                locals = listOf(ValType.I32),
                body = listOf(
                    I32Const(3),
                    LocalSet(0),
                    Loop(
                        BlockType.Empty,
                        listOf(
                            LocalGet(0),
                            I32Const(1),
                            Numeric(0x6B),
                            LocalTee(0),
                            BrIf(0),
                        ),
                    ),
                    LocalGet(0),
                ),
            )
            exports += Export("countdown", ExportDesc.Function(0))
        }

        for (mode in CheckpointMode.entries) {
            val instance = Instance(
                Store(StoreConfig(checkpointMode = mode)),
                module,
                ResolvedImports(),
            )
            assertEquals(listOf(Value.I32(0)), instance.invoke("countdown"))
        }
    }

    @Test
    fun trapAfterLocallyAdvancedProgramCounterReportsCurrentInstruction(): Unit = runBlocking {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I64))
            functions += Function(
                typeIndex = 0,
                locals = emptyList(),
                body = listOf(I64Const(12), I64Const(0), Numeric(0x7F)),
            )
            exports += Export("divide", ExportDesc.Function(0))
        }
        val trap = assertFailsWith<ExecutionTrap> {
            Instance(module).invoke("divide")
        }

        assertEquals(TrapKind.INTEGER_DIVIDE_BY_ZERO, trap.kind)
        assertEquals(2, trap.guestStack.single().instructionIndex)
    }

    @Test
    fun pausedCheckpointPublishesProgramCounterAndCountdownForSnapshotResume(): Unit = runBlocking {
        val module = moduleReturning(
            listOf(
                I32Const(1),
                I32Const(2),
                Numeric(0x6A),
                I32Const(4),
                Numeric(0x6A),
            ),
        )
        lateinit var pause: PauseHandle
        var pauseRequested = false
        val store = Store(
            StoreConfig(
                checkpointInterval = 2,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        if (!pauseRequested && instructionIndex == 1) {
                            pauseRequested = true
                            pause = store.requestPause()
                        }
                    }
                },
            ),
        )
        val instance = Instance(store, module, ResolvedImports())
        val invocation = async { instance.invoke("value") }

        withTimeout(5_000) { store.awaitSnapshotCapturable() }
        val snapshot = store.captureSnapshotState(instance)
        assertEquals(1, snapshot.frames.single().controls.single().pc)
        assertEquals(0, snapshot.instructionsUntilCheckpoint)
        assertEquals(listOf(Value.I32(1)), snapshot.valueStack())

        pause.resume()
        assertEquals(listOf(Value.I32(7)), invocation.await())

        val restoredStore = Store(StoreConfig(checkpointInterval = 2))
        val restored = Instance(restoredStore, module, ResolvedImports())
        restoredStore.restoreSnapshotState(restored, snapshot)
        assertEquals(listOf(Value.I32(7)), restored.resume())
    }

    @Test
    fun importedCallAfterLinearInstructionsRunsExactlyOnce(): Unit = runBlocking {
        val importType = FuncType(listOf(ValType.I32), listOf(ValType.I32))
        val module = validatedModule {
            types += importType
            types += FuncType(emptyList(), listOf(ValType.I32))
            imports += Import("host", "increment", ImportDesc.Function(0))
            functions += Function(
                typeIndex = 1,
                locals = emptyList(),
                body = listOf(
                    I32Const(40),
                    I32Const(1),
                    Numeric(0x6A),
                    Call(0),
                ),
            )
            exports += Export("value", ExportDesc.Function(1))
        }
        var calls = 0
        val instance = Instance(
            Store(),
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(importType) { arguments ->
                        calls++
                        listOf(Value.I32(arguments.single().asI32() + 1))
                    },
                ),
            ),
        )

        assertEquals(listOf(Value.I32(42)), instance.invoke("value"))
        assertEquals(1, calls)
    }

    @Test
    fun genericSnapshotAndCopyBoundariesKeepRuntimeTags() {
        val reference = Value.Ref.Host(Any())
        val source = RuntimeValueStack(initialCapacity = 0)
        source.addLastI32(-17)
        source.addLastI64(Long.MAX_VALUE)
        source.addLast(reference)

        val snapshotBoundary = source.toList()
        assertEquals(Value.I32(-17), snapshotBoundary[0])
        assertEquals(Value.I64(Long.MAX_VALUE), snapshotBoundary[1])
        assertSame(reference, snapshotBoundary[2])

        val copied = RuntimeValueStack(initialCapacity = 0)
        source.copyTo(0, copied)
        source.copyTo(1, copied)
        source.copyTo(2, copied)

        assertEquals(Value.I32(-17), copied[0])
        assertEquals(Value.I64(Long.MAX_VALUE), copied[1])
        assertSame(reference, copied[2])
    }

    private fun assertHotCodeIsAligned(body: List<Instr>, hotCode: BodyPlan) {
        val ir = assertNotNull(hotCode.ir)
        assertEquals(body.size, ir.size)
        val fusions = assertNotNull(hotCode.fusions)
        assertEquals(body.size, fusions.size)
        body.indices.forEach { index ->
            assertEquals(body[index].opcode, ir[index].opcode)
        }
        assertEquals(
            Fusion.encode(Fusion.EXPRESSION, body.size),
            fusions.first(),
        )
    }

    private fun plannedExpressionBody(): List<Instr> = listOf(
        I32Const(Int.MIN_VALUE),
        I32Const(-1),
        Numeric(0x6A),
        I32Const(Int.MAX_VALUE),
        Numeric(0x73),
        LocalSet(0),
    )

    private suspend fun invokeCompareBranch(
        module: Module,
        mode: CheckpointMode,
        arguments: List<Value>,
        fused: Boolean,
    ): CompareBranchTrace {
        val checkpoints = mutableListOf<Pair<Int?, Int?>>()
        val store = Store(
            StoreConfig(
                checkpointInterval = 7,
                checkpointMode = mode,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += functionIndex to instructionIndex
                    }
                },
            ),
        )
        selectCompareBranchPlan(store, module, fused)
        val result = Instance(store, module, ResolvedImports())
            .invoke("select", arguments)
            .single()
        return CompareBranchTrace(result, checkpoints)
    }

    private suspend fun invokeCounterBackedge(
        module: Module,
        mode: CheckpointMode,
        fused: Boolean,
    ): CounterBackedgeTrace {
        val checkpoints = mutableListOf<Triple<Int?, Int?, Int>>()
        val store = Store(
            StoreConfig(
                checkpointInterval = 17,
                checkpointMode = mode,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += Triple(
                            functionIndex,
                            instructionIndex,
                            store.meter.remaining,
                        )
                    }
                },
            ),
        )
        selectCounterBackedgePlan(store, module, fused)
        val result = Instance(store, module, ResolvedImports())
            .invoke("count", listOf(Value.I32(4)))
            .single()
        return CounterBackedgeTrace(result, checkpoints)
    }

    private suspend fun invokeCounterBackedgeWithPause(
        module: Module,
        fused: Boolean,
    ): CounterBackedgeTrace = coroutineScope {
        val checkpoints = mutableListOf<Triple<Int?, Int?, Int>>()
        val pauseRequested = CompletableDeferred<PauseHandle>()
        val store = Store(
            StoreConfig(
                checkpointInterval = 17,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += Triple(
                            functionIndex,
                            instructionIndex,
                            store.meter.remaining,
                        )
                        if (checkpoints.size == 2) {
                            pauseRequested.complete(store.requestPause())
                        }
                    }
                },
            ),
        )
        selectCounterBackedgePlan(store, module, fused)
        val invocation = async {
            Instance(store, module, ResolvedImports())
                .invoke("count", listOf(Value.I32(4)))
                .single()
        }
        val pause = pauseRequested.await()
        pause.awaitPaused()
        assertEquals(StoreStatus.Paused, store.status.value)
        pause.resume()
        CounterBackedgeTrace(invocation.await(), checkpoints)
    }

    private fun selectCounterBackedgePlan(
        store: Store,
        module: Module,
        fused: Boolean,
    ) {
        val functionBody = module.functions.single().body
        val blockBody = (functionBody[2] as Block).body
        val loopBody = (blockBody.single() as Loop).body
        val plan = checkNotNull(store.code.planFor(loopBody).fusions)
        assertEquals(Fusion.encode(Fusion.UPDATE_BRANCH, 5), plan[4])
        if (!fused) plan[4] = Fusion.encode(Fusion.PAIR_SET, 4)
    }

    private suspend fun compareBranchTrap(
        module: Module,
        mode: CheckpointMode,
        fused: Boolean,
    ): TrapKind {
        val store = Store(
            StoreConfig(
                limits = ExecutionLimits(maxValueStackSlots = 2),
                checkpointMode = mode,
            ),
        )
        selectCompareBranchPlan(store, module, fused)
        return assertFailsWith<ExecutionTrap> {
            Instance(store, module, ResolvedImports())
                .invoke("select", listOf(Value.I32(1)))
        }.kind
    }

    private suspend fun assertFusedFunctionBranchListenerState(listenerThrows: Boolean) {
        val module = fusedFunctionExitModule()
        val observedCountdowns = mutableListOf<Int>()
        lateinit var store: Store
        store = Store(
            StoreConfig(
                checkpointInterval = 17,
                listener = object : ExecutionListener {
                    override fun onCallFinished(
                        instance: Instance,
                        functionIndex: Int,
                        results: List<Value>,
                    ) {
                        observedCountdowns += store.meter.remaining
                        if (listenerThrows) throw ListenerFailure()
                    }
                },
            ),
        )
        val plan = checkNotNull(store.code.planFor(module.functions.single().body).fusions)
        for (pc in listOf(0, 4, 8)) {
            assertEquals(Fusion.encode(Fusion.COMPARE_BRANCH, 4), plan[pc])
        }
        val instance = Instance(store, module, ResolvedImports())

        if (listenerThrows) {
            assertFailsWith<ListenerFailure> {
                instance.invoke("exit", listOf(Value.I32(1)))
            }
        } else {
            assertContentEquals(
                emptyList(),
                instance.invoke("exit", listOf(Value.I32(1))),
            )
        }

        assertEquals(listOf(5), observedCountdowns)
        assertEquals(5, store.meter.remaining)
    }

    private suspend fun invokeLoopCompareBranchWithPause(
        module: Module,
        fused: Boolean,
    ): CompareBranchTrace = coroutineScope {
        val checkpoints = mutableListOf<Pair<Int?, Int?>>()
        val pauseRequested = CompletableDeferred<PauseHandle>()
        val store = Store(
            StoreConfig(
                checkpointInterval = Int.MAX_VALUE,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += functionIndex to instructionIndex
                        if (checkpoints.size == 2) {
                            pauseRequested.complete(store.requestPause())
                        }
                    }
                },
            ),
        )
        val functionBody = module.functions.single().body
        val loopBody = (functionBody[2] as Loop).body
        val plan = checkNotNull(store.code.planFor(loopBody).fusions)
        assertEquals(Fusion.encode(Fusion.COMPARE_BRANCH, 4), plan[4])
        if (!fused) plan[4] = Fusion.encode(Fusion.PAIR, 3)

        val invocation = async {
            Instance(store, module, ResolvedImports()).invoke("count").single()
        }
        val pause = pauseRequested.await()
        pause.awaitPaused()
        assertEquals(StoreStatus.Paused, store.status.value)
        pause.resume()
        CompareBranchTrace(invocation.await(), checkpoints)
    }

    private suspend fun invokeImportedCompareBranchWithPendingPause(
        module: Module,
        fused: Boolean,
    ): PendingPauseCompareBranchTrace = coroutineScope {
        val gate = CompletableDeferred<Unit>()
        val checkpoints = mutableListOf<Pair<Int?, Int?>>()
        val store = Store(
            StoreConfig(
                checkpointInterval = Int.MAX_VALUE,
                checkpointMode = CheckpointMode.Enabled,
                listener = object : ExecutionListener {
                    override fun onCheckpoint(
                        store: Store,
                        functionIndex: Int?,
                        instructionIndex: Int?,
                    ) {
                        checkpoints += functionIndex to instructionIndex
                    }
                },
            ),
        )
        val compareBranchBody = (module.functions.single().body[1] as Block).body
        val plan = checkNotNull(store.code.planFor(compareBranchBody).fusions)
        assertEquals(Fusion.encode(Fusion.COMPARE_BRANCH, 4), plan[1])
        if (!fused) plan[1] = Fusion.encode(Fusion.PAIR, 3)
        val instance = Instance(
            store,
            module,
            ResolvedImports(
                functions = listOf(
                    HostImport(FuncType(emptyList(), emptyList())) {
                        gate.await()
                        emptyList()
                    },
                ),
            ),
        )
        val invocation = async {
            instance.invoke("select", listOf(Value.I32(1))).single()
        }
        store.status.first { it == StoreStatus.InHostImport }
        val pause = store.requestPause()
        gate.complete(Unit)
        try {
            val result = withTimeout(5_000) { invocation.await() }
            PendingPauseCompareBranchTrace(
                result = result,
                checkpoints = checkpoints.toList(),
                status = store.status.value,
                pausePending = store.controller.pausePending,
            )
        } finally {
            pause.resume()
        }
    }

    private fun selectCompareBranchPlan(
        store: Store,
        module: Module,
        fused: Boolean,
    ) {
        val functionBody = module.functions.single().body
        val compareBranchBody = (functionBody.first() as Block).body
        val plan = checkNotNull(store.code.planFor(compareBranchBody).fusions)
        assertEquals(Fusion.encode(Fusion.COMPARE_BRANCH, 4), plan[1])
        if (!fused) plan[1] = Fusion.encode(Fusion.PAIR, 3)
    }

    private fun compareBranchModule(localLimit: Boolean = false): Module = validatedModule {
        val parameters =
            if (localLimit) listOf(ValType.I32, ValType.I32) else listOf(ValType.I32)
        val comparisonRight: Instr =
            if (localLimit) LocalGet(1) else I32Const(2)
        types += FuncType(parameters, listOf(ValType.I32))
        functions += Function(
            0,
            emptyList(),
            listOf(
                Block(
                    BlockType.Single(ValType.I32),
                    listOf(
                        I32Const(41),
                        LocalGet(0),
                        comparisonRight,
                        Numeric(0x48),
                        BrIf(0),
                        Instr.Drop(),
                        I32Const(99),
                    ),
                ),
                I32Const(1),
                Numeric(0x6A),
            ),
        )
        exports += Export("select", ExportDesc.Function(0))
    }

    private fun counterBackedgeModule(): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        functions += Function(
            typeIndex = 0,
            locals = listOf(ValType.I32),
            body = listOf(
                I32Const(0),
                LocalSet(1),
                Block(
                    BlockType.Empty,
                    listOf(
                        Loop(
                            BlockType.Empty,
                            listOf(
                                LocalGet(1),
                                LocalGet(0),
                                Numeric(0x4F),
                                BrIf(1),
                                LocalGet(1),
                                I32Const(1),
                                Numeric(0x6A),
                                LocalSet(1),
                                Br(0),
                            ),
                        ),
                    ),
                ),
                LocalGet(1),
            ),
        )
        exports += Export("count", ExportDesc.Function(0))
    }

    private fun loopCompareBranchModule(): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(
            0,
            listOf(ValType.I32),
            listOf(
                I32Const(0),
                LocalSet(0),
                Loop(
                    BlockType.Empty,
                    listOf(
                        LocalGet(0),
                        I32Const(1),
                        Numeric(0x6A),
                        LocalSet(0),
                        LocalGet(0),
                        I32Const(2),
                        Numeric(0x48),
                        BrIf(0),
                    ),
                ),
                LocalGet(0),
            ),
        )
        exports += Export("count", ExportDesc.Function(0))
    }

    private fun importedCompareBranchModule(): Module = validatedModule {
        types += FuncType(emptyList(), emptyList())
        types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
        imports += Import("host", "gate", ImportDesc.Function(0))
        functions += Function(
            1,
            emptyList(),
            listOf(
                Call(0),
                Block(
                    BlockType.Single(ValType.I32),
                    listOf(
                        I32Const(41),
                        LocalGet(0),
                        I32Const(2),
                        Numeric(0x48),
                        BrIf(0),
                        Instr.Drop(),
                        I32Const(99),
                    ),
                ),
                I32Const(1),
                Numeric(0x6A),
            ),
        )
        exports += Export("select", ExportDesc.Function(1))
    }

    private fun fusedFunctionExitModule(): Module = validatedModule {
        types += FuncType(listOf(ValType.I32), emptyList())
        functions += Function(
            typeIndex = 0,
            locals = emptyList(),
            body = listOf(
                LocalGet(0),
                I32Const(0),
                Numeric(0x48),
                BrIf(0),
                LocalGet(0),
                I32Const(1),
                Numeric(0x48),
                BrIf(0),
                LocalGet(0),
                I32Const(2),
                Numeric(0x48),
                BrIf(0),
            ),
        )
        exports += Export("exit", ExportDesc.Function(0))
    }

    private fun unvalidatedFusedFunctionBranchModule(depth: Int): Module =
        unvalidatedModule {
            types += FuncType(listOf(ValType.I32), emptyList())
            functions += Function(
                typeIndex = 0,
                locals = emptyList(),
                body = listOf(
                    LocalGet(0),
                    I32Const(1),
                    Numeric(0x48),
                    BrIf(depth),
                ),
            )
            exports += Export("branch", ExportDesc.Function(0))
        }

    private fun moduleReturning(body: List<Instr>): Module = validatedModule {
        types += FuncType(emptyList(), listOf(ValType.I32))
        functions += Function(0, emptyList(), body)
        exports += Export("value", ExportDesc.Function(0))
    }

    private data class CompareBranchTrace(
        val result: Value,
        val checkpoints: List<Pair<Int?, Int?>>,
    )

    private data class CounterBackedgeTrace(
        val result: Value,
        val checkpoints: List<Triple<Int?, Int?, Int>>,
    )

    private data class PendingPauseCompareBranchTrace(
        val result: Value,
        val checkpoints: List<Pair<Int?, Int?>>,
        val status: StoreStatus,
        val pausePending: Boolean,
    )

    private class ListenerFailure : RuntimeException()
}
