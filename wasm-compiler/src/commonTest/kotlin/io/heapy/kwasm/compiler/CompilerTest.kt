package io.heapy.kwasm.compiler

import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.Optimized
import io.heapy.kwasm.fixtures.contractBytes
import io.heapy.kwasm.ir.SsaOp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal val contract = Module.decode(contractBytes)
internal fun index(name: String): Int = (contract.export(name)!!.desc as ExportDesc.Function).index

class CompilerTest {
    @Test
    fun validatedGuestCanBeLoweredAtAllThreeGranularitiesWithoutInstantiation() {
        val generator = KotlinGenerator(canonicalizeNaNs = true)
        val compiler = KwasmCompiler(contract, generator)
        assertEquals(Compilation.Declined(Refusal.ImportedFunction), compiler.compileFunction(0))
        assertFailsWith<IllegalArgumentException> { compiler.compileFunction(-1) }
        val loop = index("loop")
        val region = assertIs<Compilation.Emitted<KotlinRegion>>(compiler.compileRegion(loop, listOf(0))).output
        assertEquals(0, region.layout.entries.first().parents.size)
        assertEquals(1, region.layout.entries.size)
        assertTrue("do {" in region.source && "covered" in region.source && "val h" in region.source)
        assertTrue("when (block)" !in region.source)
        val function = assertIs<Compilation.Emitted<KotlinRegion>>(compiler.compileFunction(loop)).output
        assertEquals(region.layout.root, function.layout.entries[1].body)
        assertEquals(2, function.layout.entries.size)
        assertEquals(Compilation.Declined(Refusal.UnsupportedBody), compiler.compileRegion(loop, listOf(1)))
        val result = compiler.compileModule()
        assertEquals(mapOf(Refusal.UnsupportedBody to 1), result.refusals)
        assertEquals(Optimized.artifact.id, result.id)
        assertEquals(result.kotlinSources(), KwasmCompiler(Module.decode(contractBytes), generator).compileModule().kotlinSources())
        assertFailsWith<IllegalArgumentException> { result.kotlinSources("../outside") }
        assertFailsWith<IllegalArgumentException> { result.kotlinSources(objectName = "Outside/Source") }
    }

    @Test
    fun numberedGuestsCanShareAGeneratedSourceDirectory() {
        val result = KwasmCompiler(contract, KotlinGenerator()).compileModule()
        val first = result.kotlinSources(objectName = "Guest1")
        val tenth = result.kotlinSources(objectName = "Guest10")
        assertTrue(first.size > 1)
        assertTrue(first.keys.intersect(tenth.keys).isEmpty())
    }

    @Test
    fun everyRecoveryHasAConcreteSourcePointAndTheFullOperandTuple() {
        var checked = 0
        KwasmCompiler(contract, object : CodeGenerator<Unit> {
            override val spec = Optimized.spec
            override val passes = LoopPasses()
            override fun emit(plan: RegionPlan): Compilation<Unit> {
                for (block in plan.flow.blocks) for ((j, op) in block.instructions.withIndex()) {
                    if (op.op == SsaOp.Call) assertTrue(block.successors.single().target in plan.entryBlocks)
                    val recovery = op.recovery ?: continue
                    val point = plan.layout.exits[plan.exit(block.index, j) - 1]
                    assertEquals(op.position.body, point.body)
                    assertEquals(op.position.pc, point.pc)
                    assertEquals(op.position.parents, point.parents.filterIndexed { i, _ -> i % 2 == 0 })
                    assertEquals(op.position.bases, point.parents.filterIndexed { i, _ -> i % 2 == 1 })
                    assertEquals(recovery.size, point.stack.length)
                    checked++
                }
                return Compilation.Emitted(Unit, 0)
            }
        }).compileModule()
        assertTrue(checked >= 16)
    }
}
