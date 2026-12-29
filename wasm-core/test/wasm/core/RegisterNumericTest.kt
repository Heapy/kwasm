package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Br
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.F32Const
import io.heapy.kwasm.binary.Instr.F64Const
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.numericOperator
import io.heapy.kwasm.binary.scalarAccess
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterSite
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RegisterNumericTest {
    private val scalarOpcodes = (0x45..0xc4) + ((0..7) + (0x80..0xbb)).map { (it shl 8) or 0xfc }
    private val scalar = StoreConfig(fuelEnabled = true, initialFuel = 10_000, instructionCosts = InstructionCostTable { 1L })

    private fun program(params: List<ValType>, result: ValType, instructions: List<Instr>, memory: Boolean = false): Module =
        validatedModule(ModuleFeatures(roundingVariants = true)) {
            types += FuncType(params, listOf(result))
            if (memory) memories += Memory(MemoryType(Limits(1u, 2u)))
            functions += Function(0, emptyList(), listOf(Loop(BlockType.Single(result), instructions)))
        }

    private fun samples(type: ValType): List<Value> = when (type) {
        ValType.I32 -> listOf(Int.MIN_VALUE, -1, 0, 31, Int.MAX_VALUE).map(Value::I32)
        ValType.I64 -> listOf(Long.MIN_VALUE, -1L, 0L, 63L, Long.MAX_VALUE).map(Value::I64)
        ValType.F32 -> listOf(-0f, 0f, Float.MIN_VALUE, -3.25f, Float.POSITIVE_INFINITY, Float.fromBits(0x7fc01234)).map(Value::F32)
        ValType.F64 -> listOf(-0.0, 0.0, Double.MIN_VALUE, -3.25, Double.POSITIVE_INFINITY, Double.fromBits(0x7ff8000012345678L)).map(Value::F64)
        else -> error("unsupported sample type $type")
    }

    private fun Value.bits(): Long = when (this) {
        is Value.I32 -> v.toLong()
        is Value.I64 -> v
        is Value.F32 -> v.toRawBits().toLong()
        is Value.F64 -> v.toRawBits()
        else -> error("expected a scalar")
    }

    @Test
    fun allScalarSignaturesMatchSingleSteppingOnBitsAndTraps(): Unit = runBlocking {
        for (opcode in scalarOpcodes) {
            val op = checkNotNull(numericOperator(opcode))
            val params = List(op.arity) { op.input }
            val module = program(params, op.result, List(op.arity) { LocalGet(it) } + op)
            val plan = module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false)
            val context = "opcode=0x${opcode.toString(16)}"
            assertNotNull(plan, context).verifyStackMaps(module, 0)
            assertEquals(op.mayTrap, plan.sites.indices.any {
                plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.CHECKED
            }, context)
            val guest = instance(module)
            val reference = instance(module, scalar)
            val inputs = samples(op.input)
            for (i in inputs.indices) {
                val args = List(op.arity) { inputs[(i + it) % inputs.size] }
                val expected = try {
                    reference.invokeFunction(0, args).single()
                } catch (ordinary: ExecutionTrap) {
                    val actual = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, args) }
                    assertEquals(ordinary.kind, actual.kind, context)
                    assertEquals(ordinary.guestStack, actual.guestStack, context)
                    continue
                }
                val actual = guest.invokeFunction(0, args).single()
                assertEquals(expected::class, actual::class, context)
                assertEquals(expected.bits(), actual.bits(), "$context args=$args")
            }
            assertEquals(1, guest.store.codeCacheStats().registerPrograms, context)
            if (opcode >= 0x80fc) assertEquals(inputs.size.toLong(), guest.store.registerEntries, context)
        }
    }

    @Test
    fun aDirectedOperationAfterLoadKeepsItsEntireSubopcode(): Unit = runBlocking {
        val module = program(
            listOf(ValType.F64, ValType.I32), ValType.F64,
            listOf(LocalGet(0), LocalGet(1), Instr.Load(0x2b, 3, 0u), Numeric(0x86fc)), memory = true,
        )
        val plan = assertNotNull(module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false))
        plan.verifyStackMaps(module, 0)
        val guest = instance(module, scalar.copy(instructionCosts = null))
        val reference = instance(module, scalar)
        try {
            for (target in listOf(guest, reference)) {
                target.memories.single().storeI64(0, Double.MIN_VALUE.toRawBits())
                val result = target.invokeFunction(0, listOf(Value.F64(1.0), Value.I32(0)))
                assertEquals(1.0.toRawBits() + 1, result.single().bits())
            }
            assertEquals(0L, reference.store.registerEntries)
            assertEquals(1L, guest.store.registerEntries)
            assertEquals(reference.store.fuel, guest.store.fuel)
        } finally {
            guest.store.cancel()
            reference.store.cancel()
        }
    }

    @Test
    fun constantArgumentsFoldOnlyWhenTheOperationCannotTrap(): Unit = runBlocking {
        for (opcode in scalarOpcodes) {
            val op = checkNotNull(numericOperator(opcode))
            val values = List(op.arity) { index ->
                val n = if (index == 0) 9 else 3
                when (op.input) {
                    ValType.I32 -> I32Const(n)
                    ValType.I64 -> I64Const(n.toLong())
                    ValType.F32 -> F32Const(n.toFloat())
                    ValType.F64 -> F64Const(n.toDouble())
                    else -> error("invalid scalar type")
                }
            }
            val module = program(emptyList(), op.result, values + op)
            val plan = checkNotNull(module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false))
            val operations = plan.sites.indices.map { plan.code[it * RegisterOp.WIDTH] and 255 }
            val message = "opcode=0x${opcode.toString(16)}"
            if (op.mayTrap) assertTrue(ScalarOp.CHECKED in operations, message)
            else assertEquals(listOf(ScalarOp.CONST, ScalarOp.RETURN), operations, message)
            val reference = instance(module, scalar)
            val guest = instance(module, scalar.copy(instructionCosts = null))
            assertEquals(reference.invokeFunction(0).single().bits(), guest.invokeFunction(0).single().bits(), message)
            assertEquals(reference.store.fuel, guest.store.fuel, message)
            reference.store.cancel()
            guest.store.cancel()
        }
    }

    @Test
    fun integerIdentitiesUseTheWholeLiteralAndPreserveTrapOrder(): Unit = runBlocking {
        val identities = listOf(
            0x7c to 0L, 0x7d to 0L, 0x7e to 1L, 0x83 to -1L, 0x84 to 0L, 0x85 to 0L,
            0x86 to 64L, 0x87 to -64L, 0x88 to Long.MIN_VALUE, 0x89 to 128L, 0x8a to 0L,
        )
        val identity = program(listOf(ValType.I64), ValType.I64, buildList {
            add(I64Const(-1L))
            add(I64Const(1L))
            add(LocalGet(0))
            add(Numeric(0x7e))
            add(Numeric(0x83))
            for ((op, n) in identities) {
                add(I64Const(n))
                add(Numeric(op))
            }
        })
        fun Module.ops() = checkNotNull(planRegisterBody(0, functions.single().body, ControlKind.Function, null, false))
            .let { plan -> plan.sites.indices.map { plan.code[it * RegisterOp.WIDTH] and 255 } }
        assertEquals(listOf(ScalarOp.RETURN), identity.ops())
        val nonIdentity = program(listOf(ValType.I64), ValType.I64, listOf(
            I64Const(1L shl 32), LocalGet(0), Numeric(0x7c), I64Const(0xffff_ffff), Numeric(0x83),
        ))
        assertEquals(2, nonIdentity.ops().count { it == ScalarOp.NUMERIC })
        for (module in listOf(identity, nonIdentity)) {
            val guest = instance(module, scalar.copy(instructionCosts = null))
            val reference = instance(module, scalar)
            for (x in samples(ValType.I64)) {
                val args = listOf(x)
                assertEquals(reference.invokeFunction(0, args), guest.invokeFunction(0, args))
                assertEquals(reference.store.fuel, guest.store.fuel)
            }
            reference.store.cancel()
            guest.store.cancel()
        }

        val effects = program(listOf(ValType.I32, ValType.I64), ValType.I64, listOf(
            I64Const(0), LocalGet(0), Instr.Load(0x29, 0, 0u), LocalGet(1), Numeric(0x7f), Numeric(0x7e),
            I64Const(-1), Numeric(0x84),
        ), memory = true)
        val ops = effects.ops()
        assertTrue(ScalarOp.LOAD in ops && ScalarOp.CHECKED in ops && ScalarOp.NUMERIC !in ops)
        val guest = instance(effects, scalar.copy(instructionCosts = null))
        val reference = instance(effects, scalar)
        guest.store.enableProfiling()
        for (address in listOf(-1, 0)) {
            val args = listOf(Value.I32(address), Value.I64(0))
            val expected = assertFailsWith<ExecutionTrap> { reference.invokeFunction(0, args) }
            val actual = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, args) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
            assertEquals(reference.store.fuel, guest.store.fuel)
        }
        val profile = checkNotNull(guest.store.executionProfile())
        assertEquals(1L, profile.rejections[Rejection.Range])
        assertEquals(1L, profile.rejections[Rejection.Arithmetic])
        assertEquals(2L, profile.interpreterExits)
        reference.store.cancel()
        guest.store.cancel()
    }

    @Test
    fun equalIntegerOperandsCanFoldButEqualFloatOperandsCanBeNaNs(): Unit = runBlocking {
        for (opcode in (0x51..0x5a) + listOf(0x7d, 0x83, 0x84, 0x85, 0x61, 0xa1)) {
            val op = checkNotNull(numericOperator(opcode))
            val module = program(listOf(op.input), op.result, listOf(LocalGet(0), LocalGet(0), op))
            val plan = checkNotNull(module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false))
            assertEquals(op.input == ValType.F64, plan.sites.indices.any {
                plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.NUMERIC
            })
            val guest = instance(module, scalar.copy(instructionCosts = null))
            val reference = instance(module, scalar)
            for (value in samples(op.input)) {
                val args = listOf(value)
                assertEquals(reference.invokeFunction(0, args).single().bits(), guest.invokeFunction(0, args).single().bits())
                assertEquals(reference.store.fuel, guest.store.fuel)
            }
            reference.store.cancel()
            guest.store.cancel()
        }
    }

    @Test
    fun foldingPreservesNegativeZeroAndLeavesArithmeticNaNsForExecution(): Unit = runBlocking {
        for (left in listOf(-0.0, Double.fromBits(0x7ff8_0000_0000_0abcL))) {
            val module = program(emptyList(), ValType.I64, listOf(
                F64Const(left), F64Const(2.0), Numeric(0xa2), Numeric(0xbd),
            ))
            val plan = checkNotNull(module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false))
            assertEquals(left.isNaN(), plan.sites.indices.any {
                plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.NUMERIC
            })
            val guest = instance(module)
            assertEquals(left.toRawBits(), guest.invokeFunction(0).single().bits())
            guest.store.cancel()
        }
    }

    @Test
    fun arithmeticWithTwoNaNsRespectsThePayloadPolicyBeforeReinterpretation(): Unit = runBlocking {
        for (opcode in listOf(0x92, 0x94, 0xa0, 0xa2)) {
            val single = opcode < 0xa0
            val canonical = if (single) 0x7fc0_0000L else 0x7ff8_0000_0000_0000L
            fun literal(bits: Long) = if (single) F32Const(Float.fromBits(bits.toInt())) else F64Const(Double.fromBits(bits))
            for (extra in listOf(0L, 0x1234L)) {
                val inputs = listOf(literal(canonical or extra), literal(canonical or (extra shl 1)))
                val module = program(
                    emptyList(), if (single) ValType.I32 else ValType.I64,
                    inputs + Numeric(opcode) + Numeric(if (single) 0xbc else 0xbd),
                )
                for (canonicalize in listOf(false, true)) {
                    val guest = instance(module, StoreConfig(canonicalizeNaNs = canonicalize))
                    val result = guest.invokeFunction(0).single().bits()
                    val magnitude = result and if (single) Int.MAX_VALUE.toLong() else Long.MAX_VALUE
                    // The host may propagate either payload or produce another arithmetic NaN.
                    assertEquals(canonical, magnitude and canonical)
                    if (extra == 0L) assertEquals(canonical, magnitude)
                    if (canonicalize) assertEquals(canonical, result)
                    assertEquals(if (canonicalize) 0 else 1, guest.store.code.registers.programs)
                    guest.store.cancel()
                }
            }
        }
    }

    @Test
    fun allLoadsFeedEitherSideOfASubtractionWithoutClobberingTheOtherOperand(): Unit = runBlocking {
        for (opcode in 0x28..0x35) for (reverse in listOf(false, true)) {
            val access = checkNotNull(scalarAccess(opcode))
            val subtract = when (access.type) {
                ValType.I32 -> 0x6b
                ValType.I64 -> 0x7d
                ValType.F32 -> 0x93
                ValType.F64 -> 0xa1
                else -> error("non-scalar load")
            }
            val instructions = buildList {
                if (reverse) add(LocalGet(1))
                add(LocalGet(0))
                add(Instr.Load(opcode, 0, 5u))
                if (!reverse) add(LocalGet(1))
                add(Numeric(subtract))
                add(LocalSet(1))
                add(LocalGet(1))
            }
            val module = program(listOf(ValType.I32, access.type), access.type, instructions, memory = true)
            val guest = instance(module, scalar.copy(instructionCosts = null))
            val reference = instance(module, scalar)
            val start = 65_536 - access.width
            for (vm in listOf(guest, reference)) {
                vm.memories.single().store(start.toLong(), ByteArray(access.width) { (0x3ff000003f8000feL ushr (8 * it)).toByte() })
            }
            val context = "opcode=0x${opcode.toString(16)} reverse=$reverse"
            fun args(address: Int) = listOf(Value.I32(address), samples(access.type)[3])
            val expected = reference.invokeFunction(0, args(start - 5)).single()
            val actual = guest.invokeFunction(0, args(start - 5)).single()
            assertEquals(expected.bits(), actual.bits(), context)
            val pairs = guest.store.codeCacheStats().registerSuperinstructions
            assertEquals(if (USE_REGISTER_SUPERINSTRUCTIONS) 1 else 0, pairs, context)
            for (address in listOf(start - 4, -1)) {
                val ordinary = assertFailsWith<ExecutionTrap> { reference.invokeFunction(0, args(address)) }
                val trap = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, args(address)) }
                assertEquals(ordinary.guestStack, trap.guestStack, context)
                assertEquals(ordinary.message, trap.message, context)
                assertEquals(reference.store.fuel, guest.store.fuel, context)
            }
            reference.store.cancel()
            guest.store.cancel()
        }
    }

    @Test
    fun aLoadMayReplaceItsZeroOffsetWithAFullLiteralButNeverHideATrap(): Unit = runBlocking {
        for (offset in listOf(0uL, 3uL)) for (operation in listOf(0x73, 0x6d)) {
            val literal = if (operation == 0x73) Int.MIN_VALUE + 42 else 0
            val module = program(listOf(ValType.I32), ValType.I32, listOf(
                LocalGet(0), Instr.Load(0x2d, 0, offset), I32Const(literal), Numeric(operation),
            ), memory = true)
            val guest = instance(module)
            guest.memories.single().storeByte(offset.toLong(), 0x81)
            if (operation == 0x73) {
                assertEquals(listOf(Value.I32(0x81 xor literal)), guest.invokeFunction(0, listOf(Value.I32(0))))
            } else {
                assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, listOf(Value.I32(0))) }
            }
            val paired = USE_REGISTER_SUPERINSTRUCTIONS && offset == 0uL && operation == 0x73
            assertEquals(if (paired) 1 else 0, guest.store.codeCacheStats().registerSuperinstructions)
            guest.store.cancel()
        }
    }

    @Test
    fun allMemoryWidthsObserveTheLiveBoundAndLeaveNoPartialWrites(): Unit = runBlocking {
        for (op in 0x28..0x3e) {
            val access = checkNotNull(scalarAccess(op))
            val load = op <= 0x35
            val params = if (load) listOf(ValType.I32) else listOf(ValType.I32, access.type)
            val code = if (load) listOf(LocalGet(0), Instr.Load(op, 0, 1u)) else
                listOf(LocalGet(0), LocalGet(1), Instr.Store(op, 0, 1u), LocalGet(1))
            val module = program(params, access.type, code, memory = true)
            val guest = instance(module)
            val reference = instance(module, scalar)
            val start = 65_536 - access.width - 1
            val payload = samples(access.type).last()
            fun args(address: Int) = if (load) listOf(Value.I32(address)) else listOf(Value.I32(address), payload)
            for (host in listOf(guest, reference)) {
                for (i in 1..8) host.memories.single().storeByte((65_536 - i).toLong(), 256 - i)
            }
            val context = "opcode=0x${op.toString(16)}"
            val expected = reference.invokeFunction(0, args(start)).single()
            val actual = guest.invokeFunction(0, args(start)).single()
            assertEquals(expected.bits(), actual.bits(), context)
            // Both tiers share byte readers. Check the little-endian result independently.
            if (load) {
                val bits = when (op) {
                    0x28, 0x2a, 0x34 -> 0xfffe_fdfc.toInt().toLong()
                    0x29, 0x2b -> 0xfffe_fdfc_fbfa_f9f8uL.toLong()
                    0x2c, 0x30 -> -1L
                    0x2d, 0x31 -> 255L
                    0x2e, 0x32 -> -2L
                    0x2f, 0x33 -> 65_534L
                    0x35 -> 0xfffe_fdfcL
                    else -> error(context)
                }
                assertEquals(bits, actual.bits(), context)
            } else {
                val bytes = ByteArray(access.width) { (payload.bits() ushr (8 * it)).toByte() }
                assertContentEquals(bytes, guest.memories.single().load(start + 1L, access.width), context)
            }
            for (address in listOf(start + 1, -1)) {
                val ordinary = assertFailsWith<ExecutionTrap> { reference.invokeFunction(0, args(address)) }
                val trap = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, args(address)) }
                assertEquals(ordinary.kind, trap.kind, context)
                assertEquals(ordinary.guestStack, trap.guestStack, context)
            }
            assertContentEquals(reference.memories.single().load(65_520, 16), guest.memories.single().load(65_520, 16), context)
            assertEquals(1, guest.store.code.registers.programs, context)
        }
    }

    @Test
    fun aMixedLoopReconstructsTheTakenEdgeBeforeMovingOverlappingArguments(): Unit = runBlocking {
        val triple = listOf(ValType.I64, ValType.F32, ValType.F64)
        val body = listOf(
            LocalSet(2), LocalSet(1), LocalSet(0), I32Const(111),
            LocalGet(0), I64Const(0x1_0000_0001), Numeric(0x7c),
            LocalGet(1), F32Const(0.5f), Numeric(0x92),
            LocalGet(2), F64Const(0.25), Numeric(0xa1),
            LocalGet(3), I32Const(1), Numeric(0x6b), LocalTee(3), BrIf(0), Br(1),
        )
        val module = validatedModule {
            types += FuncType(triple + ValType.I32, triple)
            types += FuncType(triple, triple)
            functions += Function(0, emptyList(), listOf(
                LocalGet(0), LocalGet(1), LocalGet(2), Loop(BlockType.TypeIndex(1), body),
            ))
        }
        val args = listOf(Value.I64(1), Value.F32(1f), Value.F64(-1.0), Value.I32(3))
        val expected = listOf(Value.I64(0x3_0000_0004), Value.F32(2.5f), Value.F64(-1.75))
        val reference = instance(module, observed)
        assertEquals(expected, reference.invokeFunction(0, args))
        for (mode in CheckpointMode.entries) {
            val guest = instance(module, StoreConfig(checkpointMode = mode))
            assertEquals(expected, guest.invokeFunction(0, args))
            assertEquals(1, guest.store.code.registers.programs)
            if (mode == CheckpointMode.Enabled) {
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
        }
        val guest = instance(module)
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = args)
        val frame = store.stack.frames.last()
        val plan = assertNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertTrue(plan.mixed)
        val pause = store.requestPause()
        try {
            assertFalse(plan.execute(store, frame))
            assertEquals(body.indexOf(BrIf(0)), frame.controls.last().pc)
            assertEquals(
                listOf(Value.I32(111), Value.I64(0x1_0000_0002), Value.F32(1.5f), Value.F64(-1.25), Value.I32(2)),
                store.stack.values.toList(),
            )
            val snapshot = RuntimeStoreSnapshot(
                guest.captureRuntimeSnapshot(copyMemories = true), store.stack.values.toList(),
                store.stack.snapshotFrames(guest), null, store.fuel, store.meter.remaining,
            )
            val restored = instance(module)
            restored.store.restoreSnapshotState(restored, snapshot)
            assertEquals(expected, restored.resume())
            assertEquals(reference.store.meter.remaining, restored.store.meter.remaining)
        } finally {
            pause.resume()
            store.cancel()
        }
    }

    @Test
    fun aFaultPreservesTheOldLocalAndTheRawBitsOfAliasedOperands() {
        val module = program(
            listOf(ValType.F64, ValType.I64, ValType.I32),
            ValType.F64,
            listOf(
                LocalGet(0), F64Const(2.0), LocalSet(0), LocalGet(2), LocalGet(1),
                Instr.Store(0x37, 0, 0u),
            ),
            memory = true,
        )
        val guest = instance(module)
        val store = guest.store
        val args = listOf(Value.F64(Double.fromBits(0x7ff832109abcdef0L)), Value.I64(Long.MIN_VALUE + 1), Value.I32(-1))
        guest.prepareCall(0, tail = false, arguments = args)
        val frame = store.stack.frames.last()
        val plan = assertNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertFalse(plan.execute(store, frame))
        assertEquals(5, frame.controls.last().pc)
        assertEquals(listOf(args[0], args[2], args[1]).map { it.bits() }, store.stack.values.toList().map { it.bits() })
        assertEquals(Value.F64(2.0), store.stack.locals[0])
        val at = plan.sites.indices.single { plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.STORE }
        val source = plan.sites[at]
        plan.sites[at] = RegisterSite(source.pc, source.height, source.offset, -1, source.after)
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(module, 0) }
        plan.sites[at] = source
        val map = source.recovery
        plan.code[map] = plan.code[map] xor (1 shl 24)
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(module, 0) }
        store.cancel()
    }

    @Test
    fun deterministicFloatingPointFallbackPreservesConstantBits(): Unit = runBlocking {
        val nan = Float.fromBits(0x7fc01234)
        val module = program(emptyList(), ValType.I32, listOf(F32Const(nan), Numeric(0xbc)))
        val guest = instance(module, StoreConfig(canonicalizeNaNs = true))
        assertEquals(listOf(Value.I32(nan.toRawBits())), guest.invokeFunction(0))
        assertEquals(0, guest.store.code.registers.programs)
        assertEquals(listOf(Value.I32(nan.toRawBits())), instance(module).invokeFunction(0))
    }

    @Test
    fun integerAndFloatingLoadsReturnIdenticalBitsInDeterministicMode(): Unit = runBlocking {
        val config = StoreConfig(canonicalizeNaNs = true, fuelEnabled = true, initialFuel = 1_000)
        val bits = 0x7ff8_0000_0000_1234L
        val payload = ByteArray(8) { (bits ushr (8 * it)).toByte() }
        for (operation in listOf(
            listOf(Instr.Load(0x29, 0, 0u)),
            listOf(Instr.Load(0x2b, 0, 0u), Numeric(0xbd)),
            listOf(Instr.Load(0x29, 0, 0u), Numeric(0xbf), Numeric(0xbd)),
        )) {
            val module = program(listOf(ValType.I32), ValType.I64, listOf(LocalGet(0)) + operation, memory = true)
            val guest = instance(module, config)
            val reference = instance(module, config.copy(instructionCosts = InstructionCostTable { 1L }))
            for (vm in listOf(guest, reference)) vm.memories.single().store(1, payload)
            val args = listOf(Value.I32(1))
            val actual = guest.invokeFunction(0, args)
            assertEquals(reference.invokeFunction(0, args), actual)
            assertEquals(reference.store.fuel, guest.store.fuel)
            val integerOnly = operation.size == 1
            assertEquals(listOf(Value.I64(bits)), actual)
            assertEquals(if (integerOnly) 1 else 0, guest.store.code.registers.programs)
            guest.store.cancel()
            reference.store.cancel()
        }
    }

    @Test
    fun mixedRecursiveCallersRecoverTheirOwnLocalsAndTypedPrefixes(): Unit = runBlocking {
        val step = 0x1_0000_0001L
        val initial = 0x10_0000_0000L
        val params = listOf(ValType.I32, ValType.I64)
        val recurse = listOf(
            LocalGet(1), LocalTee(2),
            LocalGet(0), I32Const(1), Numeric(0x6b),
            LocalGet(1), I64Const(step), Numeric(0x7c), Instr.Call(0), Numeric(0x7c),
        )
        val module = validatedModule {
            types += FuncType(params, listOf(ValType.I64))
            functions += Function(0, listOf(ValType.I64, ValType.F32), listOf(
                LocalGet(0), Instr.If(
                    BlockType.Single(ValType.I64), recurse,
                    listOf(LocalGet(1), LocalGet(2), Numeric(0x7c)),
                ),
            ))
        }
        fun value(index: Int) = Value.I64(initial + step * index)
        val args = listOf(Value.I32(5), value(0))
        val expected = listOf(Value.I64(6 * initial + 15 * step))
        val ordinary = instance(module, observed)
        assertEquals(expected, ordinary.invokeFunction(0, args))
        for (mode in CheckpointMode.entries) {
            val guest = instance(module, StoreConfig(checkpointMode = mode))
            assertEquals(expected, guest.invokeFunction(0, args))
            if (mode == CheckpointMode.Enabled) {
                assertEquals(ordinary.store.meter.remaining, guest.store.meter.remaining)
            }
        }

        val stepped = instance(module, scalar)
        val metered = instance(module, scalar.copy(instructionCosts = null))
        metered.store.enableProfiling()
        try {
            assertEquals(stepped.invokeFunction(0, args), metered.invokeFunction(0, args))
            assertEquals(stepped.store.fuel, metered.store.fuel)
            assertEquals(FunctionProfile(6, 0), metered.store.functionProfile(module, 0))
            assertEquals(1L, metered.store.executionProfile()?.registerEntries)
        } finally {
            metered.store.cancel()
            stepped.store.cancel()
        }

        val guest = instance(module, StoreConfig(limits = ExecutionLimits(maxFrames = 3)))
        val store = guest.store
        guest.prepareCall(0, tail = false, arguments = args)
        val frame = store.stack.frames.last()
        val plan = assertNotNull(store.code.registers.plan(frame, frame.controls.last()))
        assertTrue(plan.mixed && plan.recursive)
        assertFalse(plan.execute(store, frame))
        assertEquals(3, store.stack.frames.size)
        assertEquals(
            (0..2).flatMap { listOf(Value.I32(5 - it), value(it), value(it), Value.F32(0f)) },
            store.stack.locals.toList(),
        )
        assertEquals(listOf(value(0), value(1), value(2), Value.I32(2), value(3)), store.stack.values.toList())
        val snapshot = RuntimeStoreSnapshot(
            guest.captureRuntimeSnapshot(copyMemories = true), store.stack.values.toList(),
            store.stack.snapshotFrames(guest), null, store.fuel, store.meter.remaining,
        )
        val restored = instance(module)
        restored.store.restoreSnapshotState(restored, snapshot)
        assertEquals(expected, restored.resume())
        assertEquals(ordinary.store.meter.remaining, restored.store.meter.remaining)
        store.cancel()
    }

    @Test
    fun recursiveWideResultsUseTheTakenReturnRegisterAndPreserveTrapLocations(): Unit = runBlocking {
        val number = 0x1234_5678_89ab_cdefL
        for (fault in listOf(false, true)) {
            val module = validatedModule {
                types += FuncType(listOf(ValType.I32, ValType.I64), listOf(ValType.I64))
                functions += Function(0, emptyList(), buildList {
                    add(Instr.Block(BlockType.Empty, listOf(
                        LocalGet(0), I32Const(1), Numeric(0x48), BrIf(0),
                        LocalGet(0), I32Const(1), Numeric(0x6b),
                        LocalGet(1), Instr.Call(0), Instr.Return,
                    )))
                    add(LocalGet(1))
                    if (fault) {
                        add(I64Const(0))
                        add(Numeric(0x7f))
                    }
                })
            }
            val guest = instance(module)
            val reference = instance(module, observed)
            val args = listOf(Value.I32(7), Value.I64(number))
            if (fault) {
                val expected = assertFailsWith<ExecutionTrap> { reference.invokeFunction(0, args) }
                val actual = assertFailsWith<ExecutionTrap> { guest.invokeFunction(0, args) }
                assertEquals(TrapKind.INTEGER_DIVIDE_BY_ZERO, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
            } else {
                assertEquals(listOf(Value.I64(number)), guest.invokeFunction(0, args))
                assertEquals(listOf(Value.I64(number)), reference.invokeFunction(0, args))
                assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
            }
            assertEquals(1, guest.store.code.registers.programs)
        }
    }
}
