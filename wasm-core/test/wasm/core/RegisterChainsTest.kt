package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking

class RegisterChainsTest {
    private val i32 = BlockType.Single(ValType.I32)
    private val chain = listOf(
        LocalGet(0), LocalGet(1), Numeric(0x6a), LocalGet(2), Numeric(0x6c),
        LocalGet(0), Numeric(0x6b), LocalGet(1), Numeric(0x73),
    )

    private fun Module.plan(accumulator: Boolean = true, pairs: Boolean = true) = checkNotNull(planRegisterBody(
        0, functions.single().body, ControlKind.Function, null, false,
        accumulator = accumulator, superinstructions = pairs,
    )).also { it.verifyStackMaps(this, 0) }

    @Test
    fun allFourSchedulesUseTheSameDefinitionsPeakAndSourceCosts(): Unit = runBlocking {
        val program = module(parameters = 3, body = listOf(Loop(i32, chain)))
        for (accumulator in listOf(false, true)) for (pairs in listOf(false, true)) {
            val plan = program.plan(accumulator, pairs)
            assertEquals(2, plan.peak)
            assertEquals(10, plan.frameCost)
            assertEquals(if (pairs) 3 else 5, plan.sites.size)
            assertEquals(if (pairs) 2 else 0, plan.superinstructions)
            assertEquals(if (!accumulator) 0 else if (pairs) 1 else 3, plan.accumulatorTransfers)
            assertEquals(0, plan.sites[0].pc)
            assertEquals(1, plan.sites[0].offset)
            assertEquals(if (pairs) 6 else 4, plan.sites[0].after)
            assertEquals(10, plan.sites[plan.sites.size - 1].offset)
        }
        val guest = instance(program, StoreConfig(fuelEnabled = true, initialFuel = 500))
        for (a in listOf(0, -31, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertEquals(listOf(Value.I32(((a + 9) * 7 - a) xor 9)), guest.invokeI32(a, 9, 7))
        }
        assertEquals(460L, guest.store.fuel)
        val stats = guest.store.codeCacheStats()
        val selected = program.plan(USE_REGISTER_ACCUMULATOR, USE_REGISTER_SUPERINSTRUCTIONS)
        assertEquals(selected.accumulatorTransfers, stats.registerAccumulatorTransfers)
        assertEquals(selected.superinstructions, stats.registerSuperinstructions)
        assertEquals(selected.code.size * Int.SIZE_BYTES, stats.registerCodeBytes)
        assertEquals(selected.sites.size * Long.SIZE_BYTES, stats.registerSiteBytes)
        guest.store.cancel()
    }

    @Test
    fun eitherOperandCanBeTheIntermediateOfANoncommutativeOperation(): Unit = runBlocking {
        val program = module(parameters = 3, body = listOf(Loop(i32, listOf(
            LocalGet(0), LocalGet(1), LocalGet(2), Numeric(0x6b), Numeric(0x6b),
            LocalGet(1), Numeric(0x73), I32Const(-91), Numeric(0x6b),
        ))))
        val plan = program.plan()
        assertEquals(2, plan.superinstructions)
        assertEquals(RegisterOp.REVERSE, plan.code[0] and RegisterOp.REVERSE)
        val guest = instance(program)
        for (b in listOf(0, 7, -13, Int.MIN_VALUE)) {
            assertEquals(listOf(Value.I32(((43 - (b - 3)) xor b) + 91)), guest.invokeI32(43, b, 3))
        }
        guest.store.cancel()
    }

    @Test
    fun signedLiteralsShareOneWordOnlyWhenBothFit(): Unit = runBlocking {
        for ((x, y) in listOf(-32768 to 32767, 32767 to -32768, 32768 to 7, 42 to -32769, 128 to Int.MIN_VALUE)) {
            val program = module(parameters = 1, body = listOf(Loop(i32, listOf(
                LocalGet(0), I32Const(x), Numeric(0x6b), I32Const(y), Numeric(0x6c),
            ))))
            val plan = program.plan()
            val fits = x == x.toShort().toInt() && y == y.toShort().toInt()
            assertEquals(if (fits) 1 else 0, plan.superinstructions)
            assertEquals(if (fits) 0 else 1, plan.accumulatorTransfers)
            val guest = instance(program)
            assertEquals(listOf(Value.I32((123 - x) * y)), guest.invokeI32(123))
            guest.store.cancel()
        }
    }

    @Test
    fun dependentLoadsReplayEachFaultWithTheOriginalStackAndFuel(): Unit = runBlocking {
        fun pointer(offset: ULong) = module(parameters = 1, pages = 1u, body = listOf(Loop(i32, listOf(
            I32Const(49), LocalGet(0), I32Const(1), Numeric(0x6a),
            Instr.Load(0x28, 0, 3u), Instr.Load(0x29, 0, offset), Numeric(0xa7), Numeric(0x6a),
        ))))
        val largeOffset = pointer(65536u).plan()
        assertEquals(0, largeOffset.sites.indices.count {
            largeOffset.code[it * RegisterOp.WIDTH] and 255 == RegisterOp.PAIR_LOAD
        })
        assertEquals(1, largeOffset.sites.indices.count {
            largeOffset.code[it * RegisterOp.WIDTH] and 255 == RegisterOp.LOAD_WIDE
        })
        val program = pointer(2u)
        val plan = program.plan()
        assertEquals(1, plan.superinstructions)
        assertEquals(1, plan.sites.indices.count { plan.code[it * RegisterOp.WIDTH] and 255 == RegisterOp.PAIR_LOAD })
        val config = StoreConfig(fuelEnabled = true, initialFuel = 1000)
        val ordinary = instance(program, config.copy(listener = I32Fixtures.observed.listener))
        val fast = instance(program, config)
        fast.store.enableProfiling()
        for (vm in listOf(ordinary, fast)) {
            val memory = vm.memories.single()
            memory.store(5, byteArrayOf(32, 0, 0, 0))
            memory.store(34, byteArrayOf(7, 0, 0, 0, 1, 2, 3, 4))
            memory.store(13, byteArrayOf(-1, -1, -1, -1))
            memory.store(21, byteArrayOf(-9, -1, 0, 0))
        }
        assertEquals(listOf(Value.I32(56)), fast.invokeI32(1))
        assertEquals(listOf(Value.I32(56)), ordinary.invokeI32(1))
        assertEquals(if (USE_REGISTER_SUPERINSTRUCTIONS) 1 else 0, fast.store.codeCacheStats().registerSuperinstructions)
        for (address in listOf(-2, 65_529, 9, 17)) {
            val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(address) }
            val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(address) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
            assertEquals(expected.message, actual.message)
            assertEquals(ordinary.store.fuel, fast.store.fuel)
        }
        assertEquals(4L, fast.store.executionProfile()?.rejections?.get(Rejection.Range))
        for (vm in listOf(ordinary, fast)) {
            assertEquals(1, vm.memories.single().grow(1))
            assertEquals(listOf(Value.I32(49)), vm.invokeI32(17))
            vm.store.cancel()
        }
    }

    private fun loadExpression(last: Boolean, offset: ULong = 0uL) = validatedModule {
        types += FuncType(listOf(ValType.I32) + List(4) { ValType.I64 }, listOf(ValType.I64))
        memories += Memory(MemoryType(Limits(1u, 2u)))
        functions += Function(0, emptyList(), listOf(Loop(BlockType.Single(ValType.I64), buildList {
            add(LocalGet(1))
            add(LocalGet(0))
            add(Instr.Load(0x29, 0, offset))
            add(Numeric(0x7d))
            add(LocalGet(2))
            add(LocalGet(3))
            add(Numeric(0x7d))
            if (last) add(LocalGet(4))
            add(Numeric(0x7d))
            if (!last) add(LocalGet(4))
            add(Numeric(0x7d))
            add(LocalGet(3))
            add(Numeric(0x89))
        })))
    }

    @Test
    fun aLoadCanJoinEitherOuterUseAndReplayBeforeAnyArithmetic(): Unit = runBlocking {
        for (last in listOf(false, true)) {
            val program = loadExpression(last)
            val plan = program.plan()
            assertEquals(1, plan.superinstructions)
            assertEquals(1, plan.accumulatorTransfers)
            assertEquals(RegisterOp.LOAD_TREE, plan.code[0] and 255)
            assertEquals(last, plan.code[2] and RegisterOp.TREE_LOAD_LAST != 0)
            assertEquals(1, plan.sites[0].pc)
            assertEquals(2, plan.sites[0].offset)
            assertEquals(11, plan.sites[0].after)
            assertEquals(1, plan.operand(plan.sites[0], 0))
            val separate = loadExpression(last, offset = 1u).plan()
            assertEquals(RegisterOp.LOAD_WIDE, separate.code[0] and 255)
            assertEquals(plan.sites.size + 1, separate.sites.size)
            val config = StoreConfig(fuelEnabled = true, initialFuel = 1000)
            val reference = instance(program, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val fast = instance(program, config)
            fast.store.enableProfiling()
            for (guest in listOf(reference, fast)) {
                guest.memories.single().store(65_528, byteArrayOf(5, 6, 7, 8, 1, 2, 3, 4))
            }
            val operands = listOf(Value.I64(Long.MIN_VALUE), Value.I64(27), Value.I64(39), Value.I64(0x1234_5678_9090L))
            for (address in listOf(65_528, 65_529, -1, Int.MIN_VALUE, 0)) {
                val args = listOf(Value.I32(address)) + operands
                if (address in 0..65_528) {
                    assertEquals(reference.invokeFunction(0, args), fast.invokeFunction(0, args))
                } else {
                    val expected = assertFailsWith<ExecutionTrap> { reference.invokeFunction(0, args) }
                    val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, args) }
                    assertEquals(expected.kind, actual.kind)
                    assertEquals(expected.guestStack, actual.guestStack)
                }
                assertEquals(reference.store.fuel, fast.store.fuel)
            }
            assertEquals(3L, fast.store.executionProfile()?.rejections?.get(Rejection.Range))
            reference.store.cancel()
            fast.store.cancel()
        }
    }

    @Test
    fun aLoadTreeMustHaveTheEncodedWidthAndCompatiblePureOperators() {
        val program = loadExpression(last = true)
        val plan = program.plan()
        for ((pos, word) in listOf(
            1 to (plan.code[1] xor (1 shl 30)),
            1 to (plan.code[1] or 127),
            2 to (plan.code[2] and 0xffffff),
            2 to ((plan.code[2] and 0xffffff) or (0x7f shl 24)),
            2 to ((plan.code[2] and 0xffffff) or (0xa0 shl 24)),
        )) {
            val original = plan.code[pos]
            plan.code[pos] = word
            assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
            plan.code[pos] = original
        }
    }

    @Test
    fun aCopyBeforeABackedgeIsVisibleOnFallthroughAndBeforeAPendingPoll(): Unit = runBlocking {
        val wide = 0x7fff_0000_0000_0001L
        for (zero in listOf(false, true)) {
            val program = validatedModule {
                types += FuncType(listOf(ValType.I32, ValType.I64), listOf(ValType.I64))
                functions += Function(0, listOf(ValType.I64), listOf(
                    Loop(BlockType.Empty, buildList {
                        add(LocalGet(0))
                        add(I32Const(if (zero) 1 else -1))
                        add(Numeric(0x6a))
                        add(Instr.LocalSet(0))
                        add(LocalGet(1))
                        add(Instr.LocalSet(2))
                        add(LocalGet(0))
                        if (zero) add(Numeric(0x45))
                        add(Instr.BrIf(0))
                    }),
                    LocalGet(2),
                ))
            }
            val plan = program.plan()
            val row = plan.sites.indices.single { plan.code[it * RegisterOp.WIDTH] and 255 == RegisterOp.COPY_BACK }
            assertEquals(6, plan.sites[row].pc)
            assertEquals(1, plan.superinstructions)
            assertEquals(program.plan(pairs = false).sites.size - 1, plan.sites.size)
            val config = StoreConfig(fuelEnabled = true, initialFuel = 1_000)
            val guest = instance(program, config)
            val reference = instance(program, config.copy(instructionCosts = InstructionCostTable { 1L }))
            val args = listOf(Value.I32(if (zero) -1 else 4), Value.I64(wide))
            assertEquals(reference.invokeFunction(0, args), guest.invokeFunction(0, args))
            assertEquals(reference.store.fuel, guest.store.fuel)
            val store = guest.store
            guest.prepareCall(0, tail = false, arguments = args)
            val frame = store.stack.frames.last()
            val admitted = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
            val before = store.meter.remaining
            val pause = store.requestPause()
            try {
                assertFalse(admitted.execute(store, frame))
                assertEquals(6, frame.controls.last().pc)
                assertEquals(before - 7, store.meter.remaining)
                assertEquals(wide, store.stack.locals.numericBits(frame.localsBase + 2))
                assertEquals(if (zero) 0 else 3, store.stack.locals.getI32(frame.localsBase))
            } finally {
                pause.resume()
                store.cancel()
                reference.store.cancel()
            }
        }
    }

    @Test
    fun aWideTripleForwardsBothWordsThroughTwoRightInputs(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.I64, ValType.I64, ValType.I32), listOf(ValType.I64))
            functions += Function(0, emptyList(), listOf(Loop(BlockType.Single(ValType.I64), listOf(
                LocalGet(0), LocalGet(1), LocalGet(2), Numeric(0xad), Numeric(0x7d),
                Numeric(0x7d), Numeric(0x79),
            ))))
        }
        val plan = program.plan()
        assertEquals(1, plan.superinstructions)
        assertEquals(1, plan.accumulatorTransfers)
        assertEquals(RegisterOp.CHAIN_WIDE, plan.code[0] and 255)
        assertEquals(RegisterOp.REVERSE, plan.code[0] and RegisterOp.REVERSE)
        assertEquals(RegisterOp.REVERSE_LAST, plan.code[2] and RegisterOp.REVERSE_LAST)
        val guest = instance(program)
        val a = 0x7fff_0000_1234_5678L
        val b = 0x7ffc_0000_8765_4321L
        for (c in listOf(1, -1, Int.MIN_VALUE)) {
            val expected = (a - (b - c.toUInt().toLong())).countLeadingZeroBits().toLong()
            val args = listOf(Value.I64(a), Value.I64(b), Value.I32(c))
            assertEquals(listOf(Value.I64(expected)), guest.invokeFunction(0, args))
        }
        guest.store.cancel()
    }

    @Test
    fun theLastWideOperatorRetainsItsPrefixAndMustBePureAndWellTyped(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(listOf(ValType.F64), listOf(ValType.I64))
            functions += Function(0, emptyList(), listOf(
                LocalGet(0), Numeric(0x9a), Numeric(0x99), Numeric(0x07fc),
            ))
        }
        val plan = program.plan()
        assertEquals(1, plan.superinstructions)
        assertEquals(0, plan.accumulatorTransfers)
        assertEquals(0x07fc, plan.code[2] ushr 8)
        val guest = instance(program)
        for ((x, expected) in listOf(
            -12.75 to 12L, Long.MIN_VALUE.toDouble() to Long.MIN_VALUE,
            Double.POSITIVE_INFINITY to -1L, Double.NaN to 0L,
        )) {
            assertEquals(listOf(Value.I64(expected)), guest.invokeFunction(0, listOf(Value.F64(x))))
        }
        guest.store.cancel()
        val valid = plan.code[2]
        for (invalid in listOf(0xb0 shl 8, 0x79 shl 8, valid or RegisterOp.REVERSE_LAST, valid or 255)) {
            plan.code[2] = invalid
            assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
        }
    }

    @Test
    fun aLocalNeededAtAFaultCannotBeForwardedAway() {
        val program = module(parameters = 2, pages = 1u, body = listOf(Loop(i32, listOf(
            LocalGet(0), LocalGet(1), Numeric(0x6a), Instr.LocalTee(0),
            LocalGet(1), Numeric(0x6b), Instr.Load(0x28, 0, 0u),
        ))))
        val plan = program.plan()
        assertEquals(0, plan.superinstructions)
        assertEquals(0, plan.accumulatorTransfers)
        val guest = instance(program)
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = listOf(Value.I32(-1), Value.I32(10)))
        val frame = store.stack.frames.last()
        val admitted = checkNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertFalse(admitted.execute(store, frame))
        assertEquals(9, store.stack.locals.getI32(frame.localsBase))
        assertEquals(listOf(Value.I32(-1)), store.stack.values.toList())
        assertEquals(6, frame.controls.last().pc)
        store.cancel()
    }

    @Test
    fun aBackedgeAliasDoesNotKeepAnEarlierStackDefinitionAlive(): Unit = runBlocking {
        val program = module(parameters = 2, body = listOf(
            Loop(BlockType.Empty, listOf(
                LocalGet(1), LocalGet(0), Numeric(0x6a), LocalGet(0), Numeric(0x77),
                LocalGet(1), Numeric(0x73), I32Const(16777619), Numeric(0x6c), Instr.LocalSet(1),
                LocalGet(0), I32Const(1), Numeric(0x6b), Instr.LocalTee(0), Instr.BrIf(0),
            )),
            LocalGet(1),
        ))
        val plan = program.plan()
        assertEquals(2, plan.superinstructions)
        assertEquals(1, plan.accumulatorTransfers)
        val config = StoreConfig(fuelEnabled = true, initialFuel = 1000)
        val reference = instance(program, config.copy(instructionCosts = InstructionCostTable { 1L }))
        val guest = instance(program, config)
        assertEquals(reference.invokeI32(47, 42), guest.invokeI32(47, 42))
        assertEquals(reference.store.fuel, guest.store.fuel)
        reference.store.cancel()
        guest.store.cancel()
    }

    @Test
    fun checkedPlansRejectBypassedOrMissingDefinitionsAndTrappingPairs() {
        val program = module(parameters = 3, body = listOf(Loop(i32, listOf(LocalGet(2), Instr.BrIf(0)) + chain)))
        val plan = program.plan()
        assertEquals(ScalarOp.IF_TRUE, plan.code[0] and 255)
        assertEquals(1, plan.accumulatorTransfers)
        assertEquals(2, plan.superinstructions)
        // Jump directly to the second pair, bypassing its accumulator producer.
        plan.code[2] = 2
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(program, 0) }
        val missing = program.plan(pairs = false)
        val header = RegisterOp.WIDTH
        missing.code[header] = missing.code[header] xor (RegisterOp.ACC shl RegisterOp.PAYLOAD_SHIFT)
        assertFailsWith<IllegalStateException> { missing.verifyStackMaps(program, 0) }
        val trapping = program.plan(accumulator = false)
        val inputs = header + 1
        trapping.code[inputs] = (trapping.code[inputs] and 0xffffff) or (0x6d shl 24)
        assertFailsWith<IllegalStateException> { trapping.verifyStackMaps(program, 0) }
        val late = program.plan()
        val secondInputs = inputs + RegisterOp.WIDTH
        late.code[secondInputs] = (late.code[secondInputs] and (255 shl 16).inv()) or (RegisterOp.ACC shl 16)
        assertFailsWith<IllegalStateException> { late.verifyStackMaps(program, 0) }
    }

    @Test
    fun oneDefinitionCanSupplyBothOperandsButCannotDisappearAtAJoin(): Unit = runBlocking {
        val doubles = listOf(
            LocalGet(0), LocalGet(1), Numeric(0x6b), Instr.LocalTee(0), LocalGet(0), Numeric(0x6a),
        )
        val program = module(parameters = 2, body = listOf(Loop(i32, doubles)))
        val plan = program.plan()
        assertEquals(0, plan.superinstructions)
        assertEquals(1, plan.accumulatorTransfers)
        val guest = instance(program)
        assertEquals(listOf(Value.I32(-6)), guest.invokeI32(1, 4))
        guest.store.cancel()

        val merged = module(parameters = 3, body = listOf(Loop(i32, listOf(
            Instr.Block(i32, listOf(
                LocalGet(0), LocalGet(2), Instr.BrIf(0), LocalGet(1), Numeric(0x6b),
            )),
            LocalGet(1), Numeric(0x6c),
        ))))
        val joined = merged.plan()
        assertEquals(0, joined.accumulatorTransfers)
        assertEquals(0, joined.superinstructions)
        val choose = instance(merged)
        assertEquals(listOf(Value.I32(-12)), choose.invokeI32(1, 4, 0))
        assertEquals(listOf(Value.I32(4)), choose.invokeI32(1, 4, 1))
        choose.store.cancel()
    }
}
