package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Simd
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.SimdOperator
import io.heapy.kwasm.binary.ValType.I32
import io.heapy.kwasm.binary.ValType.V128
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class VectorKernelTest {
    private val config = StoreConfig(initialFuel = 10_000, fuelEnabled = true, canonicalizeNaNs = true)
    private fun op(sub: Int) = checkNotNull(SimdOperator.fromCode(sub))
    private fun expression(
        x: Int = 0, y: Int = 0, out: Int = 0, opcode: Int = 0xae, gap: List<Instr> = emptyList(),
    ) = listOf(LocalGet(out), LocalGet(x), Simd.Memory(op(0), 0, 0, 1u)) + gap + listOf(
        LocalGet(y), Simd.Memory(op(0), 0, 0, 2u), checkNotNull(op(opcode).plain),
        Simd.Memory(op(11), 0, 0, 3u),
    )

    private fun guestProgram(code: List<Instr>, memoryCount: Int = 1): Module = validatedModule {
        types += FuncType(listOf(I32, I32, V128), listOf(V128, I32))
        repeat(memoryCount) { memories += Memory(MemoryType(Limits(1u, null))) }
        functions += Function(0, emptyList(), listOf(LocalGet(2)) + code + LocalGet(0))
    }

    private fun loop() = guestProgram(listOf(Instr.Loop(BlockType.Empty, expression() + listOf(
        LocalGet(0), Instr.I32Const(16), Instr.Numeric(0x6a), Instr.LocalTee(0),
        LocalGet(1), Instr.Numeric(0x49), Instr.BrIf(0),
    ))))

    private class Probe(val after: (Int) -> Unit = {}) : VectorCompiler {
        val specs = mutableListOf<VectorKernelSpec>()
        var runs = 0
        override fun compile(spec: VectorKernelSpec): VectorKernel {
            specs += spec
            check(spec.operation.subOpcode == 0xae)
            return VectorKernel { memory, p ->
                val result = IntArray(4) { i ->
                    memory.readWord(p + spec.left + 4 * i) + memory.readWord(p + spec.right + 4 * i)
                }
                for (i in result.indices) memory.writeWord(p + spec.output + 4 * i, result[i])
                after(++runs)
            }
        }
    }

    private fun guest(module: Module, compiler: VectorCompiler?, cfg: StoreConfig = config) =
        instance(module, cfg).also {
            if (compiler != null) it.store.installVectorCompiler(compiler)
            it.memories.single().store(0, ByteArray(160) { p -> (p * 73 + 41).toByte() })
        }

    private val prefix = vector(-1, 0x7fff_0000_0000_ffffL)
    private fun args(start: Int = 0, end: Int = 80) = listOf(Value.I32(start), Value.I32(end), prefix)

    @Test
    fun onlySingleEntrySameBaseIntegerChainsBecomeKernels() {
        val compiler = Probe()
        fun plan(module: Module, backend: VectorCompiler? = compiler) = assertNotNull(module.planRegisterBody(
            0, module.functions.single().body, ControlKind.Function, null, false,
            superinstructions = true, vectorCompiler = backend,
        )).also { it.verifyStackMaps(module, 0) }
        for (different in listOf(
            expression(x = 1), expression(y = 1), expression(out = 1),
            expression(opcode = 0xd5), expression(opcode = 0xe4), expression(opcode = 0x0e),
            expression(gap = listOf(Instr.Nop)),
        )) assertNull(plan(guestProgram(different)).kernels)
        val module = guestProgram(expression() + expression())
        assertNull(plan(module, null).kernels)
        assertNull(plan(module, VectorCompiler { null }).kernels)
        val plan = plan(module)
        assertEquals(2, compiler.specs.size)
        assertEquals(2, assertNotNull(plan.kernels).size)
        val index = plan.sites.indices.first { plan.code[it * RegisterOp.WIDTH] and 255 == RegisterOp.VECTOR_KERNEL }
        plan.code[index * RegisterOp.WIDTH + 2]--
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(module, 0) }
        val count = RegisterOp.ACC + 1
        val many = plan(guestProgram(List(count) { expression() }.flatten()))
        assertEquals(count, assertNotNull(many.kernels).size)
        assertEquals(0, many.accumulatorTransfers)
    }

    @Test
    fun aFailedRangeGuardReplaysTheExactLoadOrStoreWithItsOriginalFuel() = runBlocking {
        val module = guestProgram(expression())
        val compiler = Probe()
        val fast = guest(module, compiler)
        val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
        for (start in listOf(-1, 65520, 65519, 65518)) {
            val expected = assertFailsWith<ExecutionTrap> { slow.invokeFunction(0, args(start)) }
            val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, args(start)) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertContentEquals(slow.memories.single().load(0, 65536), fast.memories.single().load(0, 65536))
        }
        assertEquals(0, compiler.runs)
        assertEquals(1, compiler.specs.size)
        assertEquals(4L, fast.store.registerExits)
        fast.store.cancel()
        slow.store.cancel()
    }

    @Test
    fun pendingPausePublishesTheBackedgeAndReentersAfterRestoreAndGrowth() = runBlocking {
        withTimeout(60_000) {
            val module = loop()
            val slow = guest(module, null)
            val expected = slow.invokeFunction(0, args())
            lateinit var pause: PauseHandle
            lateinit var fast: Instance
            val compiler = Probe { if (it == 2) pause = fast.store.requestPause() }
            fast = guest(module, compiler)
            val result = async(start = CoroutineStart.UNDISPATCHED) { fast.invokeFunction(0, args()) }
            assertFalse(result.isCompleted)
            fast.store.awaitSnapshotCapturable()
            pause.awaitPaused()
            val snapshot = fast.store.captureSnapshotState(fast)
            assertEquals(2, compiler.runs)
            assertEquals(1L, fast.store.registerExits)
            assertEquals(0, snapshot.frames.single().controls.last().pc)
            assertEquals(listOf(prefix), snapshot.valueStack())
            assertEquals(Value.I32(32), snapshot.frames.single().locals().first())
            val next = Probe()
            val restored = guest(module, next)
            restored.store.restoreSnapshotState(restored, snapshot)
            assertEquals(snapshot.instructionsUntilCheckpoint, restored.store.meter.remaining)
            pause.resume()
            assertEquals(expected, result.await())
            assertEquals(expected, restored.resume())
            assertEquals(3, next.runs)
            assertEquals(5, compiler.runs)
            for (g in listOf(fast, restored)) {
                assertEquals(slow.store.fuel, g.store.fuel)
                assertEquals(slow.store.meter.remaining, g.store.meter.remaining)
                assertContentEquals(slow.memories.single().load(0, 128), g.memories.single().load(0, 128))
                assertEquals(1L, g.memories.single().grow(1))
                assertEquals(listOf(prefix, Value.I32(65552)), g.invokeFunction(0, args(65536, 65552)))
                g.store.cancel()
            }
            slow.store.cancel()
        }
    }

    @Test
    fun cancellationStopsAtTheFirstTakenBackedge() = runBlocking {
        lateinit var fast: Instance
        val probe = Probe { fast.store.cancel() }
        fast = guest(loop(), probe)
        assertFailsWith<CancellationException> { fast.invokeFunction(0, args()) }
        assertEquals(1, probe.runs)
        assertEquals(1L, fast.store.registerExits)
    }

    @Test
    fun loopMatcherRejectsWrongStepPredicateCounterAndExtraEffects() {
        val suffix = listOf(LocalGet(0), Instr.I32Const(16), Instr.Numeric(0x6a), Instr.LocalTee(0),
            LocalGet(1), Instr.Numeric(0x49), Instr.BrIf(0))
        fun plan(body: List<Instr>, memoryCount: Int = 1) =
            guestProgram(listOf(Instr.Loop(BlockType.Empty, body)), memoryCount).let { module ->
                module.planRegisterBody(0, module.functions.single().body, ControlKind.Function, null, false,
                    superinstructions = true, loopCompiler = kotlinVectorLoops)
            }
        assertNotNull(plan(expression() + suffix)?.kernels)
        assertNull(plan(expression() + suffix, memoryCount = 2)?.kernels)
        for ((at, replacement) in listOf(
            1 to Instr.I32Const(8), 2 to Instr.Numeric(0x6b), 3 to Instr.LocalTee(1),
            4 to LocalGet(0), 5 to Instr.Numeric(0x48),
        )) {
            val changed = suffix.toMutableList()
            changed[at] = replacement
            assertNull(plan(expression() + changed)?.kernels)
        }
        assertNull(plan(expression() + Instr.Nop + suffix)?.kernels)
        assertNull(plan(expression(x = 1) + suffix)?.kernels)
        assertNull(plan(expression() + expression() + suffix)?.kernels)
    }

    @Test
    fun deniedLoopFallsBackToTheExpressionAndChargesOnlySuccessfulBindings() = runBlocking {
        val g = guest(loop(), null)
        val probe = Probe()
        g.store.enableProfiling()
        g.store.installVectorLoops(estimate = { _, _, _ -> TierEstimate(1, 50, 50, 1) }, cacheLimitBytes = 1)
        g.store.installVectorCompiler(probe)
        g.invokeFunction(0, args())
        val stats = assertNotNull(g.store.executionProfile())
        assertEquals(0L, stats.loops)
        assertEquals(5L, stats.operations)
        assertEquals(1L, stats.rejections[Rejection.Cost])
        g.store.cancel()

        val chain = guest(guestProgram(expression() + expression() + expression()), null)
        chain.store.enableProfiling()
        var attempts = 0
        chain.store.installVectorCompiler({
            if (++attempts == 1) null else probe.compile(it)
        }, { _, _, _ -> TierEstimate(10, 10, 0, 10) }, 10)
        chain.invokeFunction(0, args())
        val profile = assertNotNull(chain.store.executionProfile())
        assertEquals(2, attempts)
        assertEquals(1L, profile.operations)
        assertEquals(1L, profile.rejections[Rejection.Unsupported])
        assertEquals(1L, profile.rejections[Rejection.Cache])
        chain.store.cancel()
    }

    @Test
    fun identicalLoopsInHotAndColdFunctionsUseIndependentEstimates() = runBlocking {
        val template = loop()
        val module = validatedModule {
            types += FuncType(listOf(I32, I32, V128), listOf(V128, I32))
            memories += Memory(MemoryType(Limits(1u, null)))
            repeat(2) { functions += Function(0, emptyList(), template.functions.single().body.toList()) }
        }
        val training = guest(module, null)
        val next = guest(module, null)
        try {
            training.store.enableProfiling()
            training.invokeFunction(0, args())
            repeat(3) { training.invokeFunction(1, args()) }
            next.store.enableProfiling()
            next.store.installVectorLoops(estimate = { source, index, _ ->
                val history = assertNotNull(training.store.functionProfile(source, index))
                TierEstimate(history.entries, savingNs = 10, preparationNs = 10, cacheBytes = 8)
            }, cacheLimitBytes = 8)
            next.invokeFunction(0, args())
            assertEquals(0L, next.store.executionProfile()?.loops)
            repeat(3) { next.invokeFunction(1, args()) }
            assertEquals(3L, next.store.executionProfile()?.loops)
            assertEquals(1L, next.store.executionProfile()?.rejections?.get(Rejection.Cost))
            assertEquals(training.store.fuel, next.store.fuel)
            assertContentEquals(training.memories.single().load(0, 160), next.memories.single().load(0, 160))
        } finally {
            training.store.cancel()
            next.store.cancel()
        }
    }

    @Test
    fun loopAdmissionAccountsForPaybackAndCapacityBeforeCallingTheCompiler() = runBlocking {
        val module = loop()
        val estimate = TierEstimate(10, 5, 49, 64)
        for ((cost, rejection) in listOf(
            estimate to null,
            estimate.copy(preparationNs = 50) to Rejection.Cost,
            estimate.copy(cacheBytes = 65) to Rejection.Cache,
            estimate.copy(savingNs = -1) to Rejection.Cost,
            estimate.copy(remainingCalls = Long.MAX_VALUE, preparationNs = Long.MAX_VALUE) to null,
        )) {
            val g = guest(module, null)
            assertNull(g.store.executionProfile())
            g.store.enableProfiling(traceVectorMemory = true)
            var compiled = 0
            g.store.installVectorLoops({
                compiled++
                kotlinVectorLoops.compile(it)
            }, { _, _, _ -> cost }, 64)
            repeat(2) { assertEquals(listOf(prefix, Value.I32(80)), g.invokeFunction(0, args())) }
            val profile = assertNotNull(g.store.executionProfile())
            assertEquals(2L, profile.functions)
            assertEquals(FunctionProfile(2, 8), g.store.functionProfile(module, 0))
            assertEquals(8L, profile.backedges)
            assertEquals(480L, profile.vectorBytes)
            assertEquals(if (rejection == null) 1 else 0, compiled)
            assertEquals(if (rejection == null) 96 else 0, g.store.codeCacheStats().registerKernelBytes)
            assertEquals(if (rejection == null) 2L else 0L, profile.loops)
            assertEquals(if (rejection == null) 2L else 30L, profile.rangeChecks)
            if (rejection != null) assertEquals(1L, profile.rejections[rejection])
            g.store.cancel()
        }
    }

    @Test
    fun wholeRangeIncludesFirstIterationAndReplaysPartialWritesAtTheExactFault() = runBlocking {
        val module = loop()
        val slow = guest(module, null, config.copy(instructionCosts = InstructionCostTable { 1L }))
        val fast = guest(module, null)
        fast.store.enableProfiling()
        fast.store.installVectorLoops()
        for ((start, bound) in listOf(3 to 0, 7 to 7, 4 to 21, 1 to 79, 65517 to 65518)) {
            val input = args(start, bound)
            assertEquals(slow.invokeFunction(0, input), fast.invokeFunction(0, input))
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertContentEquals(slow.memories.single().load(0, 65536), fast.memories.single().load(0, 65536))
        }
        assertEquals(5L, fast.store.executionProfile()?.loops)
        for (start in listOf(-1, -15, 65520, 65519, 65518, 65502, 65486)) {
            val input = args(start, -1)
            for (g in listOf(slow, fast)) g.memories.single().store(65472, ByteArray(64) { it.toByte() })
            val expected = assertFailsWith<ExecutionTrap> { slow.invokeFunction(0, input) }
            val actual = assertFailsWith<ExecutionTrap> { fast.invokeFunction(0, input) }
            assertEquals(expected.kind, actual.kind)
            assertEquals(expected.guestStack, actual.guestStack)
            assertEquals(slow.store.fuel, fast.store.fuel)
            assertContentEquals(slow.memories.single().load(65472, 64), fast.memories.single().load(65472, 64))
        }
        val stats = assertNotNull(fast.store.executionProfile())
        assertEquals(5L, stats.loops)
        assertEquals(7L, stats.rejections[Rejection.Range])
        assertEquals(7L, stats.interpreterExits)
        val memory = fast.memories.single()
        assertEquals(1L, memory.grow(1))
        assertEquals(listOf(prefix, Value.I32(65568)), fast.invokeFunction(0, args(65536, 65568)))
        assertEquals(6L, fast.store.executionProfile()?.loops)
        assertEquals(2L, memory.grow(4096))
        assertFalse(memory.contiguous)
        assertEquals(listOf(prefix, Value.I32(65568)), fast.invokeFunction(0, args(65536, 65568)))
        assertEquals(6L, fast.store.executionProfile()?.loops)
        assertNotNull(fast.store.executionProfile()?.rejections?.get(Rejection.Storage))
        slow.store.cancel()
        fast.store.cancel()
    }

    @Test
    fun observationAndShortIntervalsKeepTheSourcePath() = runBlocking {
        for (cfg in listOf(
            config.copy(instructionCosts = InstructionCostTable { 1L }),
            config.copy(listener = object : ExecutionListener {}),
            config.copy(checkpointInterval = 1),
            config.copy(checkpointInterval = 14),
        )) {
            val g = guest(loop(), null, cfg)
            g.store.enableProfiling()
            g.store.installVectorLoops()
            assertEquals(listOf(prefix, Value.I32(80)), g.invokeFunction(0, args()))
            val stats = assertNotNull(g.store.executionProfile())
            assertEquals(0L, stats.loops)
            assertEquals(4L, stats.backedges)
            val reason = if (cfg.checkpointInterval <= 14) Rejection.Interval else Rejection.Observed
            assertNotNull(stats.rejections[reason])
            assertNull(stats.rejections[Rejection.Fuel])
            g.store.cancel()
        }
        val short = guest(loop(), null, config.copy(initialFuel = 1))
        short.store.enableProfiling()
        short.store.installVectorLoops()
        assertFailsWith<OutOfFuel> { short.invokeFunction(0, args()) }
        val reasons = assertNotNull(short.store.executionProfile()).rejections
        assertNotNull(reasons[Rejection.Fuel])
        assertNull(reasons[Rejection.Interval])
        short.store.cancel()
    }
}
