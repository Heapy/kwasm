package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Block
import io.heapy.kwasm.binary.Instr.BrIf
import io.heapy.kwasm.binary.Instr.BrTable
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.I64Const
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.LocalSet
import io.heapy.kwasm.binary.Instr.Loop
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.SsaOp
import io.heapy.kwasm.ir.scalarFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarFlowTest {
    private val pair = listOf(ValType.I32, ValType.I64)

    private fun Module.flow(index: Int = 0, path: List<Int> = emptyList()) =
        assertNotNull(scalarFlow(index, path)).also { flow ->
            val other = assertNotNull(scalarFlow(index, path, cacheIr = false))
            assertEquals(other.blocks, flow.blocks)
            assertEquals(other.loops, flow.loops)
            for (block in flow.blocks) {
                for (edge in block.successors) {
                    if (edge.target < 0) continue
                    val target = flow.blocks[edge.target]
                    assertTrue(block.index in target.predecessors)
                    assertEquals(edge.arguments.map { it.type }, target.parameters.map { it.type })
                    assertEquals(edge.backedge, flow.dominates(target.index, block.index))
                }
            }
        }

    @Test
    fun twoLatchesAndAnEscapeAcrossNestedHeaders() {
        val inner = Loop(BlockType.Empty, listOf(
            LocalGet(0), BrIf(2), LocalGet(1), BrIf(0), LocalGet(1), BrIf(1),
        ))
        val outer = Loop(BlockType.Empty, listOf(inner, LocalGet(0), BrIf(0)))
        val module = I32Fixtures.module(parameters = 2, body = listOf(Block(BlockType.Empty, listOf(outer)), LocalGet(0)))
        val flow = module.flow()
        assertEquals(2, flow.loops.size)
        val (a, b) = flow.loops
        assertEquals(2, a.latches.size)
        assertEquals(1, b.latches.size)
        assertTrue(a.members.containsAll(b.members))
        assertTrue(flow.dominates(a.header, b.header))
        assertFalse(flow.dominates(b.header, a.header))
        assertEquals(a.header, flow.blocks[b.header].immediateDominator)
        assertTrue(a.exits.any { it in b.exits })
        val isolated = module.flow(path = listOf(0, 0, 0))
        assertEquals(ControlKind.Loop, isolated.kind)
        assertEquals(1, isolated.loops.size)
        val exit = isolated.blocks.first().instructions.last()
        assertEquals(SsaOp.Branch, exit.op)
        assertEquals(0, exit.position.pc)
        assertEquals(emptyList(), exit.recovery)
        assertEquals(-1, isolated.blocks.first().successors.first().target)
        assertNull(module.scalarFlow(0, listOf(0)))
    }

    @Test
    fun tableChoicesCarryDistinctOverlappingTuplesToBlockAndFunction() {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), pair)
            types += FuncType(emptyList(), pair)
            functions += Function(0, emptyList(), listOf(
                I32Const(8), Block(BlockType.TypeIndex(1), listOf(
                    I32Const(9), I32Const(10), I64Const(11), LocalGet(0), BrTable(intArrayOf(0, 1), 0),
                )), Instr.Return,
            ))
        }
        val flow = module.flow()
        val table = flow.blocks.single { it.instructions.lastOrNull()?.op == SsaOp.Table }
        val (local, result, default) = table.successors
        assertEquals(local, default)
        assertEquals(listOf(3, 4), result.arguments.map { it.slot })
        assertEquals(pair, result.arguments.map { it.type })
        assertEquals(listOf(1, 2), flow.blocks[result.target].parameters.map { it.slot })
        assertEquals(listOf(2, 3), flow.blocks[local.target].parameters.map { it.slot })
        assertEquals(listOf(3, 4), local.arguments.map { it.slot })
        assertEquals(1, flow.blocks[local.target].predecessors.size)
    }

    @Test
    fun aLoopArgumentChangesNamesOnlyOnTheTakenEdge() {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), pair)
            types += FuncType(pair, pair)
            functions += Function(0, emptyList(), listOf(
                I32Const(1), I64Const(2), Loop(BlockType.TypeIndex(1), listOf(
                    I64Const(1), Numeric(0x7c), LocalGet(0), BrIf(0),
                )),
            ))
        }
        val flow = module.flow()
        val header = flow.blocks[flow.loops.single().header]
        val (back, exit) = header.successors
        assertEquals(header.index, back.target)
        assertEquals(pair, header.stack)
        assertEquals(listOf(ValType.I32) + pair, header.parameters.map { it.type })
        assertEquals(header.parameters.take(2), back.arguments.take(2))
        assertTrue(back.arguments.last().name > 0)
        assertEquals(exit.arguments, back.arguments.takeLast(2))
        // The slow exit replays br_if before it consumes the predicate.
        assertEquals(back.arguments.takeLast(2) + header.parameters.first(), header.instructions.last().recovery)
    }

    @Test
    fun liveLocalsMergeAtTheDiamondAndCallResultsHaveDistinctNames() {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), pair)
            functions += Function(0, emptyList(), listOf(LocalGet(0), I64Const(7)))
            functions += Function(0, listOf(ValType.I32, ValType.I32), listOf(
                LocalGet(0), Instr.If(BlockType.Empty,
                    listOf(I32Const(3), LocalSet(1)), listOf(I32Const(4), LocalSet(1))),
                LocalGet(1), Instr.Call(0),
            ))
        }
        val flow = module.flow(1)
        val join = flow.blocks.single { it.predecessors.size == 2 }
        assertEquals(0, join.immediateDominator)
        assertEquals(listOf(0, 1, 2), join.parameters.map { it.slot }) // All locals are observable at a call.
        val incoming = join.predecessors.map { flow.blocks[it].successors.single().arguments[1] }
        assertTrue(incoming[0].name != incoming[1].name)
        val call = join.instructions.last()
        assertEquals(SsaOp.Call, call.op)
        assertEquals(pair, call.outputs.map { it.type })
        assertEquals(2, call.outputs.map { it.name }.toSet().size)
        assertEquals(call.outputs, join.successors.single().arguments)
        assertEquals(call.inputs, call.recovery)
        assertEquals(listOf(1.inv()), flow.blocks[join.predecessors.last()].start.parents)
    }

    @Test
    fun unusedLocalsArePrunedAndAnUnconditionalBranchStillReachesTheResult() {
        val flow = I32Fixtures.module(parameters = 2, locals = 1, body = listOf(
            LocalGet(0), Instr.If(BlockType.Empty, listOf(I32Const(8), LocalSet(2)), emptyList()),
            LocalGet(1), Instr.Br(0),
        )).flow()
        val join = flow.blocks.single { it.predecessors.size == 2 }
        assertEquals(listOf(1), join.parameters.map { it.slot })
        val end = flow.blocks.last()
        assertEquals(listOf(ValType.I32), end.stack)
        assertEquals(end.parameters, end.instructions.single().inputs)
        assertEquals(join.index, end.immediateDominator)
    }
}
