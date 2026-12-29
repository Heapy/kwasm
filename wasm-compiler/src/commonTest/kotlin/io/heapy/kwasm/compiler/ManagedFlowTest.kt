package io.heapy.kwasm.compiler

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.*
import io.heapy.kwasm.fixtures.StringLoop
import io.heapy.kwasm.fixtures.StringsDispatch
import io.heapy.kwasm.fixtures.StringsGuard
import io.heapy.kwasm.fixtures.StringsInline
import io.heapy.kwasm.fixtures.stringBytes
import io.heapy.kwasm.ir.*
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.*
import kotlinx.coroutines.*

internal val strings: Module = Module.decode(stringBytes)

internal fun Module.registerArtifact(
    sites: List<CompilationSite>, mode: ManagedCalls = ManagedCalls.Inline,
): CompiledModule {
    val result = KwasmCompiler(this, ManagedRegisterGenerator(mode, canonicalizeNaNs = true)).compileModule(sites = sites)
    assertTrue(result.refusals.isEmpty(), result.refusals.toString())
    return CompiledModule(result.id, result.emitted)
}

internal fun managedVariants(artifact: CompiledModule, mode: ManagedCalls = ManagedCalls.Inline): List<CompiledModule> {
    val sites = artifact.regions.map { CompilationSite(it.layout.function, it.layout.path.toList()) }
    return listOf(artifact, strings.registerArtifact(sites, mode))
}

internal fun Store.linkStrings(artifact: CompiledModule?, profile: Boolean = true): Instance {
    if (artifact != null) {
        assertTrue(installCompiledModule(strings, artifact, artifact.id.spec))
        if (profile) enableRegionProfiling(strings)
    }
    return Instance.instantiate(this, strings)
}

class ManagedFlowTest {
    private val all by lazy { managedVariants(StringsInline.artifact) }

    @Test
    fun capabilitiesSourceEffectsAndNullableLabelTypes() {
        val loop = listOf(1, 0)
        val numeric = KwasmCompiler(strings, KotlinGenerator())
        assertIs<Compilation.Declined>(numeric.compileRegion(3, loop))
        val flow = assertNotNull(strings.scalarFlow(3, loop, references = true))
        assertSame(strings, flow.module)
        assertTrue(flow.loops.isNotEmpty())
        val ops = flow.blocks.flatMap { it.instructions }
        val calls = ops.filter { it.op == SsaOp.Call }
        assertEquals(2, calls.size)
        for (row in calls) {
            assertEquals(0x14, row.opcode)
            assertEquals(SsaEffect.Call, row.effect)
            val target = assertIs<RefType>(row.inputs.last().type)
            assertFalse(target.nullable)
            assertIs<HeapType.Index>(target.heap)
            assertEquals(row.inputs, row.recovery!!.takeLast(3))
        }
        assertTrue(ops.any { it.reference is Instr.RefCast && it.effect == SsaEffect.Checked })
        val packed = strings.scalarFlow(15, references = true)!!.blocks.flatMap { it.instructions }
        assertEquals(listOf(SsaEffect.CheckedRead, SsaEffect.CheckedRead, SsaEffect.Checked, SsaEffect.Checked),
            packed.filter { it.op == SsaOp.Reference }.map { it.effect })
        val carry = strings.scalarFlow(22, references = true)!!
        val header = carry.blocks[carry.loops.single().header]
        assertTrue(assertIs<RefType>(header.stack.single()).nullable)
        assertTrue(header.successors.any { it.backedge && it.arguments.any { v -> v.type is RefType } })
        val uncached = strings.scalarFlow(22, cacheIr = false, references = true)!!
        assertEquals(carry.blocks, uncached.blocks)
        val issues = mutableListOf<CompilationIssue>()
        val compiler = KwasmCompiler(strings, ManagedRegisterGenerator()) { issues += it }
        assertIs<Compilation.Declined>(compiler.compileFunction(2))
        assertEquals(CompilationStage.Lowering, issues.single().stage)
        assertTrue(issues.single().at.operation in setOf("RefFunc", "StructNew"))
    }

    @Test
    fun immutableReadsArePureButSimdLoadsAndStoresHaveDistinctCheckedEffects() {
        val module = Module.decode(WatComposer.compose("""
            (module (memory 1)
              (global i32 (i32.const 5))
              (global (mut i32) (i32.const 7))
              (func (param i32 i32)
                global.get 0 global.get 1 i32.add global.set 1
                local.get 0 local.get 1 v128.load v128.store))
        """))
        val flow = assertNotNull(module.scalarFlow(0, references = true))
        val ops = flow.blocks.flatMap { it.instructions }
        assertEquals(listOf(SsaEffect.Pure, SsaEffect.MutableRead),
            ops.filter { it.op == SsaOp.GlobalRead }.map { it.effect })
        assertEquals(SsaEffect.Write, ops.single { it.op == SsaOp.GlobalWrite }.effect)
        assertEquals(listOf(SsaEffect.CheckedRead, SsaEffect.CheckedWrite),
            ops.filter { it.op == SsaOp.Simd }.map { it.effect })
        assertTrue(ops.filter { it.effect.mayTrap }.all { it.recovery != null })
    }

    private data class Result(
        val values: List<Value>?, val kind: TrapKind?, val frames: List<GuestStackFrame>, val fuel: Long,
    )

    private suspend fun execute(name: String, args: List<Value>, artifact: CompiledModule?, config: StoreConfig): Result {
        val store = Store(if (artifact == null) config.copy(listener = StepInterpreter) else config)
        return try {
            val guest = store.linkStrings(artifact)
            var trap: WasmTrap? = null
            val result = try { guest.invoke(name, args) } catch (failure: WasmTrap) { trap = failure; null }
            if (artifact != null && config == settings) {
                val stats = assertNotNull(store.compiledStats())
                assertTrue(stats.entries > 0, name)
                assertEquals(0, assertNotNull(stats.managed).retained)
            }
            Result(result, trap?.kind, trap?.guestStack.orEmpty(), store.fuel)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun sameReadsTrapsAndGuestFramesOnBothBackends(): Unit = runBlocking {
        suspend fun check(name: String, args: List<Value>, expected: List<Value>?, config: StoreConfig = settings) {
            val slow = execute(name, args, null, config)
            assertEquals(expected, slow.values)
            for (artifact in all) assertEquals(slow, execute(name, args, artifact, config), "$name$args ${artifact.id.spec}")
        }
        for (left in 0..1) for (right in 0..1) {
            check("compare", i32(left, right, 97, 4), i32(1))
            check("compare", i32(left, right, 99, 4), i32(0))
            check("compare", i32(left, right, 97, 5), null)
        }
        for (view in 0..1) check("capacity", i32(view), i32(4 + view))
        check("compare", i32(0, 0, 99, 0), i32(1))
        check("badCast", emptyList(), null)
        check("null", emptyList(), null)
        check("nils", emptyList(), i32(1, 1, 0))
        check("packed", emptyList(), i32(-1, 255, -32767, 32769))
        check("ring", i32(23), i32(1, 123))
        check("find", i32(0, 3, 0), i32(-1))
        check("find", i32(0, 2, 0), i32(-2))
        check("find", i32(0, 2, 127), i32(0))
        check("find", i32(1, 2, 0), null)
        check("find", i32(2, 2, 0), null)
        for (limit in listOf(ExecutionLimits(maxFrames = 2), ExecutionLimits(maxLocalStackSlots = 10))) {
            check("find", i32(0, 2, 0), null, settings.copy(limits = limit))
        }
        for (limits in listOf(ExecutionLimits(maxFrames = 2), ExecutionLimits(maxValueStackSlots = 3),
            ExecutionLimits(maxLocalStackSlots = 9))) {
            check("compare", i32(0, 1, 97, 4), null, settings.copy(limits = limits))
        }
    }

    @Test
    fun fullBodyRetainsThePrefixThroughAFieldGetterAndReturnsInsideTheLoop(): Unit = runBlocking {
        val input = i32(0, 2, -1)
        val stepped = execute("find", input, null, settings)
        assertEquals(i32(1), stepped.values)
        for (artifact in all) {
            val store = Store(settings)
            try {
                val guest = store.linkStrings(artifact)
                assertEquals(stepped.values, guest.invoke("find", input))
                assertEquals(stepped.fuel, store.fuel)
                val stats = assertNotNull(store.compiledStats())
                assertEquals(1L, stats.entries)
                assertEquals(0L, stats.exits)
                assertEquals(1L, stats.backedges)
                val managed = assertNotNull(stats.managed)
                assertEquals(3L, managed.checks)
                assertEquals(3L, managed.inlined)
                assertEquals(0, managed.retained)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun dispatchGuardAndInlineReallyExecuteTheRequestedLoop(): Unit = runBlocking {
        for ((mode, code) in listOf(ManagedCalls.Dispatch to StringsDispatch.artifact,
            ManagedCalls.Guard to StringsGuard.artifact, ManagedCalls.Inline to StringLoop.artifact)) {
            for (artifact in managedVariants(code, mode)) {
                val store = Store(settings)
                try {
                    val guest = store.linkStrings(artifact)
                    assertEquals(i32(1), guest.invoke("compare", i32(0, 1, 97, 4)))
                    val stats = store.compiledStats()!!
                    val managed = assertNotNull(stats.managed)
                    assertEquals(40L, managed.operations)
                    assertEquals(if (mode == ManagedCalls.Dispatch) 0L else 8L, managed.checks)
                    assertEquals(if (mode == ManagedCalls.Inline) 8L else 0L, managed.inlined)
                    assertEquals(if (mode == ManagedCalls.Inline) 0L else 8L, stats.exits)
                    assertEquals(3L, stats.backedges)
                    val calls = store.regionProfile()!!.calls.filter { it.point.opcode == 0x14 }
                    assertEquals(2, calls.size)
                    assertEquals(8L, calls.sumOf { it.targets.values.sum() })
                    assertEquals(managed.checks, calls.sumOf { it.checks })
                    assertEquals(if (mode == ManagedCalls.Guard) 8L else 0L,
                        calls.sumOf { it.misses[GuardFailure.NoPlan] ?: 0L })
                    assertEquals(0, managed.retained)
                    val run = store.regionProfile()!!.regions.single { it.tier == RegionTier.Compiled && it.entries > 0 }
                    assertEquals(RegionId(3, listOf(1, 0)), run.region)
                    assertEquals(stats.instructions, run.paid)
                } finally {
                    store.cancel()
                }
            }
        }
    }

    @Test
    fun tinySlicesDeclineBeforeEntryAndFuelFreeLoopsStillRun(): Unit = runBlocking {
        for (artifact in managedVariants(StringLoop.artifact)) {
            val bound = artifact.regions.single().layout.cost
            for (policy in listOf(
                settings.copy(checkpointInterval = bound),
                settings.copy(fuelEnabled = false),
                settings.copy(fuelEnabled = false, checkpointMode = CheckpointMode.CompiledOutEquivalent),
                settings.copy(instructionCosts = InstructionCostTable { 2L }),
                settings.copy(listener = StepInterpreter),
            )) {
                val store = Store(policy)
                try {
                    val guest = store.linkStrings(artifact, profile = false)
                    val input = i32(0, 1, 97, 4)
                    assertEquals(i32(1), guest.invoke("compare", input))
                    val counts = assertNotNull(store.compiledStats())
                    if (policy.fuelEnabled) {
                        assertEquals(0L, counts.entries)
                        if (policy.checkpointInterval == bound) assertTrue(counts.refused > 0)
                        val slow = execute("compare", input, null, policy)
                        assertEquals(slow.fuel, store.fuel)
                    } else {
                        assertEquals(3L, counts.backedges)
                        assertEquals(0L, counts.exits)
                    }
                    assertNull(counts.managed)
                } finally {
                    store.cancel()
                }
            }
        }
    }

    @Test
    fun unsignedArrayBoundaryLeavesAtTheCallAndTrapsInTheGuest(): Unit = runBlocking {
        for (artifact in all) for (index in listOf(Int.MIN_VALUE, -1, 4, Int.MAX_VALUE)) {
            val store = Store(settings)
            try {
                val guest = store.linkStrings(artifact)
                val receiver = guest.invoke("make", i32(0, 80)).single()
                val trap = assertFailsWith<WasmTrap> {
                    guest.invoke("apply", listOf(receiver, Value.I32(index), Value.Ref.Func(0, guest)))
                }
                assertEquals(TrapKind.ARRAY_OUT_OF_BOUNDS, trap.kind)
                val counters = store.compiledStats()!!.managed!!
                assertEquals(1L, counters.checks)
                val site = store.regionProfile()!!.calls.single { it.checks > 0 }
                assertEquals(mapOf(GuardFailure.Read to 1L), site.misses)
                assertEquals(0L, counters.inlined)
                assertEquals(0, counters.retained)
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun changingTargetsForeignOwnersNullAndOverlappingLabelArguments(): Unit = runBlocking {
        for (artifact in all) {
            val store = Store(settings)
            try {
                val guest = store.linkStrings(artifact)
                val other = Instance.instantiate(store, strings)
                val a = guest.invoke("make", i32(0, 80)).single()
                val b = guest.invoke("make", i32(1, 90)).single()
                assertEquals(i32(260), guest.invoke("rotate", listOf(a, b)))
                val rotated = store.compiledStats()!!.managed!!
                assertEquals(1L, rotated.inlined)
                assertEquals(2L, rotated.targetMisses)
                assertEquals(i32(77, 80), guest.invoke("apply", listOf(a, Value.I32(0), Value.Ref.Func(0, guest))))
                val local = store.compiledStats()!!.managed!!
                assertEquals(2L, local.inlined)
                assertEquals(i32(77, 80), guest.invoke("apply", listOf(a, Value.I32(0), Value.Ref.Func(0, other))))
                val foreign = store.compiledStats()!!.managed!!
                assertEquals(local.inlined, foreign.inlined)
                assertEquals(local.targetMisses + 1, foreign.targetMisses)
                assertEquals(listOf(a, Value.I32(7)), guest.invoke("overlap", listOf(a, b, Value.I32(7))))
                assertSame(a, guest.invoke("merge", listOf(a, b, Value.I32(1))).single())
                assertSame(b, guest.invoke("merge", listOf(a, b, Value.I32(0))).single())
                assertSame(b, guest.invoke("carry", listOf(b, Value.I32(9))).single())
                val trap = assertFailsWith<WasmTrap> { guest.invoke("apply", listOf(a, Value.I32(0), Value.NULL_FUNC)) }
                assertEquals(TrapKind.NULL_FUNCTION_REFERENCE, trap.kind)
                val calls = store.regionProfile()!!.calls.filter { it.checks > 0 }
                assertEquals(4L, calls.sumOf { it.misses[GuardFailure.Target] ?: 0L })
                assertEquals(1L, calls.sumOf { it.targets[ObservedTarget(0, false)] ?: 0L })
                assertEquals(0, store.compiledStats()!!.managed!!.retained)
            } finally {
                store.cancel()
            }
        }
    }
}
