package io.heapy.kwasm

import io.heapy.kwasm.I32Fixtures.instance
import io.heapy.kwasm.I32Fixtures.invokeI32
import io.heapy.kwasm.I32Fixtures.module
import io.heapy.kwasm.I32Fixtures.observed
import io.heapy.kwasm.I32Fixtures.recursive
import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.LocalTee
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.RegisterOp
import io.heapy.kwasm.ir.RegisterSite
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.verifyStackMaps
import io.heapy.kwasm.ir.visitStackMaps
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class I32PlanningTest {
    @Test
    fun loopStackMapsKeepTheOuterStackAndRecoverTheTeeCondition() {
        val loop = Loop(BlockType.Empty, listOf(I32Const(0), LocalTee(0), BrIf(0), I32Const(42), LocalSet(0)))
        val module = module(locals = 1, body = listOf(Instr.I64Const(7), loop, Instr.Drop(), LocalGet(0)))
        val body = (module.functions.single().body[1] as Loop).body
        val plan = checkNotNull(module.planRegisterBody(0, body, ControlKind.Loop, null, foldExtraction = false))
        plan.verifyStackMaps(module, 0)
        val row = plan.sites.indices.first { plan.sites[it].pc == 2 }
        val site = plan.sites[row]
        assertEquals(1, site.height)
        assertEquals(0, plan.operand(site, 0))
        // Drop the condition from this detached test plan.
        plan.sites[row] = RegisterSite(site.pc, 0, site.offset, -1, site.after)
        assertFailsWith<IllegalStateException> { plan.verifyStackMaps(module, 0) }
    }

    @Test
    fun aPlanCanBeLoweredFromAnImportedMemoryDeclarationBeforeLinking() {
        val module = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            imports += Import("host", "data", ImportDesc.Memory(MemoryType(Limits(1u, null))))
            functions += Function(0, emptyList(), buildList {
                add(I32Const(8))
                add(Instr.Load(0x28, 2, 0u))
                repeat(9) {
                    add(I32Const(it))
                    add(Numeric(0x6A))
                }
            })
        }
        val body = module.functions.single().body as FrozenInstructions
        fun lower(code: ExecutableBody?) = checkNotNull(
            module.planRegisterBody(0, body, ControlKind.Function, code, foldExtraction = false),
        )
        val cached = lower(ExecutableBody(body))
        val lazy = lower(null)
        assertTrue(cached.usesMemory && !cached.recursive)
        assertContentEquals(cached.code, lazy.code)
        assertEquals(cached.sites.indices.map { cached.sites[it] }, lazy.sites.indices.map { lazy.sites[it] })
        val sites = cached.sites.indices.map { sourcePosition(0, cached.scopes[it].body, cached.sites[it].pc) }
        module.visitStackMaps(sites) { index, map ->
            assertEquals(sites[index], map.position)
            assertEquals(cached.sites[index].height, map.operands.size)
        }
    }

    @Test
    fun recursiveProgramsShareOneWorkspaceAndPublishBeforeReentry(): Unit = runBlocking {
        val store = Store()
        val guests = List(96) { Instance(store, recursive(), ResolvedImports()) }
        val scratch = store.code.registers
        assertEquals(0, scratch.scratchWords)
        guests.first().invokeI32(2, 5)
        val slots = scratch.slots
        val callers = scratch.callers
        val wordsPerPlan = scratch.usedWords - scratch.scratchWords
        assertTrue(wordsPerPlan > 0 && slots.isNotEmpty() && callers.isNotEmpty())
        fun expected(n: Int, x: Int) = listOf(Value.I32((n + 1) * (2 * x + n) / 2))
        for ((index, guest) in guests.withIndex()) {
            assertEquals(expected(6, index), guest.invokeI32(6, index))
        }
        assertEquals(guests.size, scratch.programs)
        assertEquals(wordsPerPlan * guests.size + slots.size + callers.size, scratch.usedWords)
        assertTrue(scratch.usedWords <= MAX_REGISTER_PLAN_WORDS_PER_STORE)
        val stats = store.codeCacheStats()
        assertEquals(wordsPerPlan * guests.size * Int.SIZE_BYTES, stats.registerCodeBytes + stats.registerSiteBytes)
        assertEquals((slots.size + callers.size) * Int.SIZE_BYTES, stats.registerScratchBytes)
        // The next recursive call after an exit reuses the slots just materialized as guest frames.
        val depth = callers.size + 5
        assertEquals(expected(depth, 7), guests.last().invokeI32(depth, 7))
        assertEquals(expected(4, -17), guests.first().invokeI32(4, -17))
        assertSame(slots, scratch.slots)
        assertSame(callers, scratch.callers)
        store.cancel()
    }

    @Test
    fun cachedAndLazyLoweringKeepTrappingOperatorsOutOfPureExpressions(): Unit = runBlocking {
        fun program(opcode: Int) = module(parameters = 1, body = buildList {
            add(LocalGet(0))
            repeat(8) {
                add(I32Const(1))
                add(Instr.Numeric(opcode))
            }
        })
        val add = program(0x6A)
        val divide = program(0x6D)
        for (cached in listOf(true, false)) {
            val store = Store()
            try {
                if (!cached) {
                    val bodies = FrozenInstructions.Builder()
                    repeat(MAX_IR_BODIES_PER_STORE) { store.code.planFor(bodies.freeze(listOf(I32Const(it)))) }
                }
                assertEquals(cached, store.code.planFor(add.functions.single().body).ir != null)
                assertEquals(listOf(Value.I32(42)), Instance(store, add, ResolvedImports()).invokeI32(34))
                assertEquals(1, store.codeCacheStats().registerPrograms)
                assertEquals(listOf(Value.I32(34)), Instance(store, divide, ResolvedImports()).invokeI32(34))
                assertEquals(2, store.codeCacheStats().registerPrograms)
                val plan = checkNotNull(store.code.planFor(divide.functions.single().body).registers)
                assertEquals(8, plan.sites.indices.count {
                    plan.code[it * RegisterOp.WIDTH] and 255 == ScalarOp.CHECKED
                })
            } finally {
                store.cancel()
            }
        }
    }

    @Test
    fun ineligiblePrefixesDoNotStarveLaterCodeOrRepeatPlanning(): Unit = runBlocking {
        val program = validatedModule {
            types += FuncType(emptyList(), listOf(ValType.I32))
            repeat(512) { functions += Function(0, emptyList(), listOf(I32Const(it))) }
            functions += Function(0, emptyList(), buildList {
                add(I32Const(34))
                repeat(8) {
                    add(I32Const(1))
                    add(Numeric(0x6a))
                }
            })
        }
        val guest = Instance(program)
        repeat(2) {
            repeat(512) { index -> assertEquals(listOf(Value.I32(index)), guest.invokeFunction(index)) }
            assertEquals(listOf(Value.I32(42)), guest.invokeFunction(512))
            val stats = guest.store.codeCacheStats()
            assertEquals(513, stats.plannedBodies)
            assertEquals(513, stats.registerCandidates)
            assertEquals(1, stats.registerPrograms)
            val payload = stats.registerCodeBytes + stats.registerSiteBytes + stats.registerScratchBytes
            assertTrue(payload in 1..MAX_REGISTER_PLAN_WORDS_PER_STORE * Int.SIZE_BYTES)
        }
    }

    @Test
    fun oneStoreSharesCodeAcrossInstancesButReadsEachInstancesMemory(): Unit = runBlocking {
        val program = module(
            parameters = 1, pages = 1u,
            body = listOf(Loop(
                BlockType.Single(ValType.I32),
                listOf(I32Const(11), LocalGet(0), Instr.Load(0x2d, 0, 3u), Numeric(0x6a)),
            )),
        )
        val store = Store()
        val first = Instance(store, program, ResolvedImports())
        val second = Instance(store, program, ResolvedImports())
        first.memories.single().storeByte(3, 5)
        second.memories.single().storeByte(3, 31)
        repeat(3) {
            assertEquals(listOf(Value.I32(16)), first.invokeI32(0))
            assertEquals(listOf(Value.I32(42)), second.invokeI32(0))
            assertEquals(1, store.codeCacheStats().registerPrograms)
        }
    }

    @Test
    fun plansAreBoundedAndNeverAliasDifferentInstancesInOneStore(): Unit = runBlocking {
        val store = Store()
        val guests = List(132) { n ->
            val module = module(
                parameters = 1,
                body = listOf(Loop(BlockType.Single(ValType.I32), listOf(LocalGet(0), I32Const(n), Numeric(0x6a)))),
            )
            Instance(store, module, ResolvedImports())
        }
        repeat(2) { pass ->
            for ((n, guest) in guests.withIndex()) assertEquals(listOf(Value.I32(n + pass)), guest.invokeI32(pass))
        }
        val used = store.code.registers.usedWords
        assertTrue(used in 1..MAX_REGISTER_PLAN_WORDS_PER_STORE)
        for (n in guests.indices.reversed()) assertEquals(listOf(Value.I32(n)), guests[n].invokeI32(0))
        assertEquals(used, store.code.registers.usedWords)
    }

    @Test
    fun aNegativeEntryCannotHideAnotherInstanceAtTheSameIndex(): Unit = runBlocking {
        val store = Store()
        fun guest(increment: Int, eligible: Boolean): Instance {
            val body = mutableListOf<Instr>(LocalGet(0))
            repeat(if (eligible) 8 else 1) {
                body += I32Const(increment)
                body += Numeric(0x6a)
            }
            return Instance(store, module(parameters = 1, body = body), ResolvedImports())
        }
        val first = guest(1, eligible = true)
        val short = guest(2, eligible = false)
        val last = guest(3, eligible = true)
        assertEquals(listOf(Value.I32(10)), first.invokeI32(2))
        val words = store.code.registers.usedWords
        assertTrue(words > 0)
        assertEquals(listOf(Value.I32(4)), short.invokeI32(2))
        assertEquals(words, store.code.registers.usedWords)
        repeat(3) {
            assertEquals(listOf(Value.I32(26)), last.invokeI32(2))
            assertEquals(listOf(Value.I32(4)), short.invokeI32(2))
            assertEquals(listOf(Value.I32(10)), first.invokeI32(2))
            assertEquals(2 * words - store.code.registers.scratchWords, store.code.registers.usedWords)
        }
    }

    @Test
    fun equalLengthLoopsInTheSameFunctionKeepSeparatePlansAfterSaturation(): Unit = runBlocking {
        val body = buildList {
            // Keep the entire function on the ordinary path, with individual eligible loops.
            add(Instr.RefNull(HeapType.Extern))
            add(Instr.Drop())
            for (step in 1..160) {
                val loop = listOf(
                    LocalGet(0), I32Const(step), Numeric(0x6a), LocalSet(0),
                    I32Const(0), BrIf(0),
                )
                add(Loop(BlockType.Empty, loop))
            }
            add(LocalGet(0))
        }
        val module = module(parameters = 1, body = body)
        val ordinary = instance(module, observed)
        val fast = instance(module)
        for (value in listOf(0, -1, Int.MAX_VALUE)) {
            assertEquals(ordinary.invokeI32(value), fast.invokeI32(value))
        }
        assertTrue(fast.store.code.registers.usedWords in 1..MAX_REGISTER_PLAN_WORDS_PER_STORE)
    }
}
