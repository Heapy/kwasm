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

    private fun guestProgram(code: List<Instr>): Module = validatedModule {
        types += FuncType(listOf(I32, I32, V128), listOf(V128, I32))
        memories += Memory(MemoryType(Limits(1u, null)))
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
}
