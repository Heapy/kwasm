package io.heapy.kwasm.compiler

import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.countedIterations
import io.heapy.kwasm.ir.coversIterations
import io.heapy.kwasm.ir.scalarFlow
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoopOptimizationsTest {
    private fun flow(expression: String, increment: String = "i32.const 4 i32.add") =
        assertNotNull(Module.decode(WatComposer.compose("""
            (module (memory 1)
              (func (param i32 i32 i32) (result i32) (local i32)
                (loop
                  $expression
                  local.get 0 $increment local.tee 0 local.get 1 i32.lt_u br_if 0)
                local.get 3))
        """.trimIndent())).scalarFlow(0))

    @Test
    fun proofUsesTheLargestEndAndKeepsTheRecoveryMapOfEachEffect() {
        val flow = flow("""
            local.get 0 i32.load offset=9
            local.get 0 i32.load16_u offset=11 i32.add
            local.get 2 i32.const 3 i32.mul i32.add local.set 3
            local.get 0 local.get 3 i32.store offset=15
        """.trimIndent())
        val header = flow.loops.single().header
        val body = flow.blocks[header].instructions
        val before = body.toList()
        val plan = flow.optimizeLoops().getValue(header)
        val counter = assertNotNull(plan.induction)
        assertEquals(4, counter.step)
        assertEquals(0, counter.initial.slot)
        assertEquals(1, counter.limit.slot)
        assertEquals(19L, plan.extent)
        assertEquals(listOf(SsaOp.Load, SsaOp.Store), plan.guarded.map { body[it].op })
        assertEquals(0x2f, body[plan.redundant.single()].opcode)
        assertEquals(listOf(0x6c), plan.hoisted.map { body[it].opcode })
        for (i in plan.guarded + plan.redundant) assertNotNull(body[i].recovery)
        assertEquals(before, body)
        assertTrue(flow.optimizeLoops(LoopPasses.None).isEmpty())
        val withoutIv = flow.optimizeLoops(LoopPasses(induction = false)).getValue(header)
        assertNull(withoutIv.induction)
        assertTrue(withoutIv.guarded.isEmpty())
        assertEquals(plan.redundant, withoutIv.redundant)
        val withoutRanges = flow.optimizeLoops(LoopPasses(ranges = false)).getValue(header)
        assertTrue(withoutRanges.redundant.isEmpty() && withoutRanges.guarded.isEmpty())
        assertTrue(flow.optimizeLoops(LoopPasses(invariants = false)).getValue(header).hoisted.isEmpty())
    }

    @Test
    fun unstableBoundsTrapsAndAChangeOfSsaBaseRetainTheOriginalOrder() {
        val flow = flow("""
            local.get 0 i32.load offset=8 local.set 3
            local.get 1 i32.const 1 i32.sub local.set 1
            local.get 2 local.get 2 i32.div_s local.set 0
            local.get 0 i32.load local.set 3
        """.trimIndent())
        val header = flow.loops.single().header
        val schedule = flow.optimizeLoops()[header]
        assertNull(schedule?.induction)
        assertTrue(schedule?.redundant.isNullOrEmpty())
        val instructions = flow.blocks[header].instructions
        assertTrue(schedule?.hoisted.orEmpty().none { instructions[it].recovery != null })
        assertEquals(listOf(0x28, 0x6d, 0x28, 0x49), instructions.filter { it.recovery != null }.map { it.opcode })
    }

    @Test
    fun countedLoopBoundsAreUnsignedAndAlwaysIncludeTheFirstAccess() {
        assertEquals(1, countedIterations(9, 0, 4, 0x49))
        assertEquals(1, countedIterations(7, 7, 4, 0x49))
        assertEquals(3, countedIterations(1, 12, 4, 0x49))
        assertEquals(0, countedIterations(1, 12, 4, 0x47))
        assertEquals(3, countedIterations(13, 1, -4, 0x47))
        assertEquals(3, countedIterations(13, 2, -4, 0x4b))
        assertEquals(0, countedIterations(-4, -1, 4, 0x49))
        assertEquals(0, countedIterations(0, -1, 1, 0x49))
        assertEquals(0, countedIterations(1, 0, -4, 0x4b))
        assertEquals(0, countedIterations(0, 0, 0, 0x47))
        assertTrue(coversIterations(1, 4, 3, 5, 14))
        assertFalse(coversIterations(1, 4, 3, 5, 13))
        assertTrue(coversIterations(13, -4, 3, 1, 14))
        assertFalse(coversIterations(1, -4, 2, 1, 14))
        assertFalse(coversIterations(0, 4, 0, 1, 14))
        assertFalse(coversIterations(Int.MAX_VALUE, 4, 1, Int.MAX_VALUE + 4L, Int.MAX_VALUE.toLong()))
    }

    @Test
    fun everyProvedTripCountMatchesWrappingSourceArithmetic() {
        val boundaries = listOf(0, 1, 2, 16, -1, -2, -16, Int.MIN_VALUE, Int.MAX_VALUE)
        for (start in boundaries) for (bound in boundaries) for (step in boundaries) {
            for (op in listOf(0x47, 0x49, 0x4b)) {
                val n = countedIterations(start, bound, step, op)
                if (n == 0) continue
                fun taken(k: Int): Boolean {
                    val p = (start + k * step).toUInt()
                    return when (op) {
                        0x47 -> p != bound.toUInt()
                        0x49 -> p < bound.toUInt()
                        else -> p > bound.toUInt()
                    }
                }
                assertTrue(start.toUInt().toLong() + step.toLong() * n in 0..0xffff_ffffL)
                if (n > 1) assertTrue(taken(1) && taken(n - 1))
                assertFalse(taken(n))
            }
        }
    }
}
