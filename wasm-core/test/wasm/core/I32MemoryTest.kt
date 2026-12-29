package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.planRegisterBody
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32MemoryTest {
    @Test
    fun aLongPlanPublishesItsFullRowIndexAndCountdownBeforeAFault() {
        val body = buildList<Instr> {
            // Each full-width literal needs its own row.
            add(LocalGet(0))
            repeat(299) {
                add(I32Const(65_537))
                add(Numeric(0x6a))
            }
            add(LocalSet(0))
            add(LocalGet(0))
            add(Instr.Load(0x28, 0, 65_536u))
        }
        val guest = instance(
            module(locals = 1, pages = 1u, body = body),
            StoreConfig(checkpointInterval = Int.MAX_VALUE),
        )
        val store = guest.store
        try {
            guest.prepareCall(0, tail = false, arguments = emptyList())
            val frame = store.stack.frames.last()
            val control = frame.controls.last()
            val program = checkNotNull(store.code.registers.plan(frame, control))
            assertTrue(program.sites.size > 256)
            store.meter.remaining = 1_500
            assertEquals(false, program.execute(store, frame))
            // Replay both the local read and the load. The completed prefix consumed 600 instructions.
            assertEquals(600, control.pc)
            assertEquals(900, store.meter.remaining)
            assertEquals(299 * 65_537, store.stack.locals.getI32(frame.localsBase))
            assertEquals(0, store.stack.values.size)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun aFaultingLoadPublishesTheEarlierOperand(): Unit = runBlocking {
        val module = module(
            parameters = 2,
            pages = 1u,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                LocalGet(0), LocalGet(1), Instr.Load(0x28, 0, 0u), Numeric(0x6b),
            ))),
        )
        val guest = instance(module)
        val store = guest.store
        val root = store.stack.acquireControl(
            ControlKind.Function, module.functions.single().body, 0, 0, 0, 1, 1,
        )
        val frame = store.stack.acquireFrame(guest, 0, module.functionType(0), 0, 2, 0, root)
        store.stack.frames.addLast(frame)
        store.stack.locals.addLastI32(73)
        store.stack.locals.addLastI32(-1)
        val program = checkNotNull(store.code.registers.plan(frame, root))
        assertEquals(false, program.execute(store, frame))
        assertEquals(listOf(Value.I32(73)), store.stack.values.toList())
        assertEquals(1, frame.controls.last().pc)
    }

    @Test
    fun aReadOnlyFunctionSeesHostWritesAndGrowthAndKeepsTheOriginalTrap(): Unit = runBlocking {
        for ((load, width) in listOf(0x28 to 4, 0x2c to 1, 0x2d to 1, 0x2e to 2, 0x2f to 2)) {
            val module = module(
                parameters = 1,
                pages = 1u,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(I32Const(11), LocalGet(0), Instr.Load(load, 0, 3u), Numeric(0x6a)),
                    ),
                ),
            )
            for (mode in CheckpointMode.entries) {
                val reference = instance(module, observed)
                val guest = instance(module, StoreConfig(checkpointMode = mode))
                val last = 65_536 - width - 3
                for (value in listOf(0, 0x81, 0x92)) {
                    for (vm in listOf(reference, guest)) {
                        vm.memories.single().store((last + 3).toLong(), ByteArray(width) { value.toByte() })
                    }
                    assertEquals(reference.invokeI32(last), guest.invokeI32(last))
                    if (mode == CheckpointMode.Enabled) {
                        assertEquals(reference.store.meter.remaining, guest.store.meter.remaining)
                    }
                }
                assertTrue(guest.store.code.registers.usedWords > 0)
                for (address in listOf(last + 1, -1)) {
                    val expected = assertFailsWith<ExecutionTrap> { reference.invokeI32(address) }
                    val actual = assertFailsWith<ExecutionTrap> { guest.invokeI32(address) }
                    assertEquals(expected.kind, actual.kind)
                    assertEquals(expected.guestStack, actual.guestStack)
                    assertEquals(expected.message, actual.message)
                }
                for (vm in listOf(reference, guest)) {
                    val memory = vm.memories.single()
                    assertEquals(1, memory.grow(1))
                    memory.store(65_539L, ByteArray(width) { 0x7f })
                }
                assertEquals(reference.invokeI32(65_536), guest.invokeI32(65_536))
            }
        }
    }

    @Test
    fun arithmeticBetweenALoadAndAStoreKeepsBothTrapSitesAndTheStackPeak(): Unit = runBlocking {
        val module = module(
            parameters = 2,
            pages = 1u,
            body = listOf(Loop(BlockType.Single(ValType.I32), listOf(
                LocalGet(0), LocalGet(1), LocalGet(0), Instr.Load(0x2d, 0, 0u),
                I32Const(5), Numeric(0x77), Numeric(0x73),
                Instr.Store(0x36, 0, 1u),
                LocalGet(0), Instr.Load(0x28, 0, 1u),
            ))),
        )
        val body = module.functions.single().body
        val plan = checkNotNull(module.planRegisterBody(0, body, ControlKind.Function, null, false))
        assertTrue(plan.sites.indices.any { index ->
            val row = index * RegisterOp.WIDTH
            plan.code[row] and 255 == 0x73 && plan.code[row + 1] ushr 16 == 0x77
        })
        for (mode in CheckpointMode.entries) {
            val ordinary = instance(module, observed)
            val fast = instance(module, StoreConfig(checkpointMode = mode))
            for (guest in listOf(ordinary, fast)) guest.memories.single().storeByte(11, 0xb5)
            assertEquals(ordinary.invokeI32(11, -42), fast.invokeI32(11, -42))
            assertTrue(fast.store.code.registers.usedWords > 0)
            for (address in listOf(65_533, 65_535, -1)) {
                val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(address, 43) }
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(address, 43) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                if (mode == CheckpointMode.Enabled) {
                    assertEquals(ordinary.store.meter.remaining, fast.store.meter.remaining)
                }
            }
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
        }
        val limits = ExecutionLimits(maxValueStackSlots = 3)
        val ordinary = instance(module, observed.copy(limits = limits))
        val fast = instance(module, StoreConfig(limits = limits))
        val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(11, -42) }
        val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(11, -42) }
        assertEquals(expected.kind, actual.kind)
        assertEquals(expected.guestStack, actual.guestStack)
    }

    @Test
    fun unalignedMemoryAccessUsesTheCurrentMemoryAndChecksTheFullRange(): Unit = runBlocking {
        for ((load, store, width) in listOf(
            Triple(0x28, 0x36, 4), Triple(0x2c, 0x3a, 1), Triple(0x2d, 0x3a, 1),
            Triple(0x2e, 0x3b, 2), Triple(0x2f, 0x3b, 2),
        )) {
            val module = module(
                parameters = 2,
                pages = 1u,
                body = listOf(
                    Loop(
                        BlockType.Single(ValType.I32),
                        listOf(
                            LocalGet(0), LocalGet(1), Instr.Store(store, 0, 3u),
                            LocalGet(0), Instr.Load(load, 0, 3u),
                        ),
                    ),
                ),
            )
            val ordinary = instance(module, observed)
            val fast = instance(module)
            val value = 0x89ab_cdefu.toInt()
            for (address in listOf(0, 2, 65_536 - width - 3)) {
                assertEquals(ordinary.invokeI32(address, value), fast.invokeI32(address, value))
            }
            assertTrue(fast.store.code.registers.usedWords > 0)
            for (address in listOf(65_536 - width - 2, -1, Int.MAX_VALUE)) {
                val expected = assertFailsWith<ExecutionTrap> { ordinary.invokeI32(address, 42) }
                val actual = assertFailsWith<ExecutionTrap> { fast.invokeI32(address, 42) }
                assertEquals(expected.kind, actual.kind)
                assertEquals(expected.guestStack, actual.guestStack)
                assertEquals(expected.message, actual.message)
            }
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
            for (guest in listOf(ordinary, fast)) assertEquals(1, guest.memories.single().grow(1))
            assertEquals(ordinary.invokeI32(65_536, value), fast.invokeI32(65_536, value))
            assertContentEquals(ordinary.memories.single().borrowBytes(), fast.memories.single().borrowBytes())
        }
    }

    @Test
    fun specializedAccessCannotSeeSparePagesAndRefreshesTheLimitAfterGrowth(): Unit = runBlocking {
        val guest = instance(validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(ValType.I32))
            memories += Memory(MemoryType(Limits(4u, 8u)))
            functions += Function(0, emptyList(), listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(LocalGet(0), I32Const(43), Instr.Store(0x36, 0, 0u), LocalGet(0), Instr.Load(0x28, 0, 0u)),
            )))
            exports += Export("run", ExportDesc.Function(0))
        })
        val memory = guest.memories.single()
        assertEquals(4, memory.grow(1))
        val end = memory.byteSize.toInt()
        assertEquals(6L * 65_536, memory.capacityBytes)
        assertEquals(listOf(Value.I32(43)), guest.invokeI32(end - 4))
        assertTrue(guest.store.code.registers.usedWords > 0)
        val trap = assertFailsWith<ExecutionTrap> { guest.invokeI32(end) }
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, trap.kind)
        assertEquals(6L * 65_536, memory.capacityBytes)
        assertEquals(5, memory.grow(1))
        assertEquals(listOf(Value.I32(43)), guest.invokeI32(end))
        guest.store.cancel()
    }

    @Test
    fun emptyMemoryAndLargeOffsetNeverWrapIntoAnArrayAccess(): Unit = runBlocking {
        val module = module(
            pages = 0u,
            body = listOf(
                Loop(BlockType.Single(ValType.I32), listOf(I32Const(0), Instr.Load(0x28, 0, Int.MAX_VALUE.toUInt()))),
            ),
        )
        val fast = instance(module)
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, assertFailsWith<ExecutionTrap> { fast.invokeI32() }.kind)
        assertTrue(fast.store.code.registers.usedWords > 0)
    }

    @Test
    fun storesBeforeASlowExitAreNotReplayed(): Unit = runBlocking {
        val module = module(
            pages = 1u,
            body = listOf(
                Loop(
                    BlockType.Single(ValType.I32),
                    listOf(
                        I32Const(0), I32Const(0), Instr.Load(0x28, 0, 0u),
                        I32Const(1), Numeric(0x6a), Instr.Store(0x36, 0, 0u),
                        I32Const(-1), Instr.Load(0x28, 0, 0u),
                    ),
                ),
            ),
        )
        for (interval in 1..12) {
            val fast = instance(module, StoreConfig(checkpointInterval = interval))
            repeat(2) { i ->
                assertEquals(
                    TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS,
                    assertFailsWith<ExecutionTrap> { fast.invokeI32() }.kind,
                )
                assertEquals(i + 1, fast.memories.single().loadByte(0))
            }
        }
    }
}
