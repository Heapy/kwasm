package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.InstructionState
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleBuilder
import io.heapy.kwasm.binary.ModuleValidator
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.branchTarget
import io.heapy.kwasm.ir.sourcePosition
import io.heapy.kwasm.ir.visitStackMaps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StackMapTest {
    private val reference = RefType(HeapType.I31, nullable = false)

    private fun program(): Module = ModuleBuilder().apply {
        types += FuncType(listOf(ValType.I32), listOf(ValType.I64))
        types += FuncType(emptyList(), emptyList())
        val inner = Instr.Block(BlockType.Single(ValType.F64), listOf(
            Instr.F64Const(3.0), Instr.LocalGet(0), Instr.BrIf(0),
        ))
        val loop = Instr.Loop(BlockType.TypeIndex(0), listOf(
            Instr.LocalGet(0), Instr.BrIf(0), Instr.Numeric(0xAC), inner, Instr.Drop(),
        ))
        functions += Function(0, listOf(ValType.I64, reference), listOf(
            Instr.I32Const(1), Instr.RefI31, Instr.LocalSet(2),
            Instr.F32Const(2f), Instr.LocalGet(0), loop,
            Instr.LocalSet(1), Instr.Drop(), Instr.LocalGet(1),
        ))
        functions += Function(1, emptyList(), listOf(Instr.Unreachable, Instr.Nop))
    }.build(ByteArray(0)).also(ModuleValidator::validate)

    @Test
    fun mapsKeepTypesInitializationAndControlTargetsAcrossOutOfOrderRequests() {
        val module = program()
        val root = module.functions[0].body
        val loop = (root[5] as Instr.Loop).body
        val block = (loop[3] as Instr.Block).body
        val sites = listOf(
            sourcePosition(0, block, 2),
            sourcePosition(0, root, 0),
            sourcePosition(0, loop, 1),
            sourcePosition(0, root, root.size),
            sourcePosition(0, block, 2),
            sourcePosition(1, module.functions[1].body, 1),
        )
        val maps = arrayOfNulls<InstructionState>(sites.size)
        module.visitStackMaps(sites) { index, state -> maps[index] = state.detach() }
        val captured = maps.requireNoNulls()
        assertEquals(sites, captured.map { it.position })
        val inner = captured.first()
        assertEquals(listOf(ValType.F32, ValType.I64, ValType.F64, ValType.I32), inner.operands)
        assertEquals(inner.operands, captured[4].operands)
        assertEquals(listOf(ValType.I32, ValType.I64, reference), inner.locals)
        assertTrue(inner.isInitialized(2))
        assertFalse(captured[1].isInitialized(2))
        assertTrue(captured[1].operands.isEmpty())
        assertEquals(listOf(ValType.F32, ValType.I32, ValType.I32), captured[2].operands)
        assertEquals(listOf(ValType.I64), captured[3].operands)
        assertFalse(captured.last().reachable)

        val exit = inner.branchTarget(0)
        assertEquals(sourcePosition(0, loop, 4), exit.continuation)
        assertEquals(2, exit.stackBase)
        assertEquals(listOf(ValType.F64), exit.arguments)
        assertEquals(1, exit.controlsToPop)
        assertFalse(exit.loopCheckpoint)

        val back = inner.branchTarget(1)
        assertEquals(sourcePosition(0, loop, 0), back.continuation)
        assertEquals(1, back.stackBase)
        assertEquals(listOf(ValType.I32), back.arguments)
        assertEquals(1, back.controlsToPop)
        assertTrue(back.loopCheckpoint)

        val result = inner.branchTarget(2)
        assertNull(result.continuation)
        assertEquals(0, result.stackBase)
        assertEquals(listOf(ValType.I64), result.arguments)
        assertEquals(3, result.controlsToPop)
        assertFailsWith<IllegalArgumentException> { inner.branchTarget(3) }
    }

    @Test
    fun bothSuccessorsOfEachConditionalBranchAcceptThePublishedState() {
        val module = program()
        val root = module.functions[0].body
        val loop = (root[5] as Instr.Loop).body
        val block = (loop[3] as Instr.Block).body

        fun checkBranch(body: List<Instr>, pc: Int, targetPc: Int, backedge: Boolean) {
            val branch = body[pc] as Instr.BrIf
            val sites = listOf(
                sourcePosition(0, body, pc),
                sourcePosition(0, body, pc + 1),
                sourcePosition(0, loop, targetPc),
            )
            val maps = arrayOfNulls<InstructionState>(sites.size)
            module.visitStackMaps(sites) { index, state -> maps[index] = state.detach() }
            val (source, fallthrough, taken) = maps.requireNoNulls()
            val edge = source.branchTarget(branch.depth)
            assertEquals(ValType.I32, source.operands.last())
            val values = source.operands.dropLast(1)
            assertEquals(values, fallthrough.operands)
            assertEquals(source.controls.size, fallthrough.controls.size)

            assertEquals(taken.position, edge.continuation)
            assertEquals(edge.arguments, values.takeLast(edge.arguments.size))
            assertEquals(values.take(edge.stackBase) + edge.arguments, taken.operands)
            assertEquals(source.controls.size - edge.controlsToPop, taken.controls.size)
            assertEquals(backedge, edge.loopCheckpoint)
        }

        checkBranch(loop, pc = 1, targetPc = 0, backedge = true)
        checkBranch(block, pc = 2, targetPc = 4, backedge = false)
    }

    @Test
    fun anotherModulesBodyCannotHitTheSameOrdinalInTheCacheOrTheWalk() {
        val module = program()
        val source = module.functions.first().body
        val own = sourcePosition(0, source, 0)
        val foreign = sourcePosition(0, program().functions.first().body, 0)
        assertEquals(own.body.ordinal, foreign.body.ordinal)
        var visits = 0
        repeat(2) { module.visitStackMaps(listOf(own)) { _, _ -> visits++ } }
        assertFailsWith<IllegalStateException> {
            module.visitStackMaps(listOf(foreign)) { _, _ -> visits++ }
        }
        assertEquals(2, visits)
        assertFailsWith<IllegalArgumentException> { sourcePosition(0, source, source.size + 1) }
    }
}
