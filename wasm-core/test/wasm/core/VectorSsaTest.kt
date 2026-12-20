package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.FrozenInstructions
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
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.ScalarGraph
import io.heapy.kwasm.ir.ScalarOp
import io.heapy.kwasm.ir.lowerScalarBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VectorSsaTest {
    private val v = ValType.V128
    private fun op(code: Int) = checkNotNull(SimdOperator.fromCode(code))
    private fun plain(code: Int) = checkNotNull(op(code).plain)

    private fun Module.graph(cached: Boolean): ScalarGraph {
        val body = functions.single().body
        val code = if (cached) ExecutableBody(body as FrozenInstructions) else null
        return assertNotNull(lowerScalarBody(0, body, ControlKind.Function, code, foldExtraction = true))
    }

    @Test
    fun ternaryOperationsReadThreeCompleteValuesBeforeReusingTheDestination() {
        for (code in listOf(0x52, 0x105)) {
            val module = validatedModule {
                types += FuncType(List(3) { v }, listOf(v))
                functions += Function(0, emptyList(), listOf(LocalGet(0), LocalGet(1), LocalGet(2), plain(code)))
            }
            for (cached in listOf(false, true)) {
                val graph = module.graph(cached)
                assertTrue(graph.domain.vectors)
                assertEquals(3, graph.peak)
                val row = graph.rows.single { it.opcode == ScalarOp.SIMD }
                assertEquals(3, row.destination)
                assertEquals(listOf(0, 1, 2), listOf(row.left, row.right, row.third))
                assertEquals(listOf(-1, -2, -3), listOf(row.leftName, row.rightName, row.thirdName))
                assertEquals(7, row.lastReads)
                assertEquals(code, row.simd.operation.subOpcode)
            }
        }
    }

    @Test
    fun aJoinWithDistinctHighWordsUsesABlockArgument() {
        val module = validatedModule {
            types += FuncType(listOf(ValType.I32), listOf(v))
            functions += Function(0, emptyList(), listOf(
                LocalGet(0),
                Instr.If(BlockType.Single(v), listOf(Simd.Constant(7, 11)), listOf(Simd.Constant(7, 12))),
                Simd.Constant(7, 13), plain(0xae),
            ))
        }
        for (cached in listOf(false, true)) {
            val graph = module.graph(cached)
            val vectors = graph.rows.filter { it.opcode == ScalarOp.SIMD }
            assertEquals(listOf(11L, 12L, 13L), vectors.mapNotNull { (it.simd as? Simd.Constant)?.high })
            assertTrue(vectors.none { it.omitted })
            assertNotNull(vectors[2].entry)
            assertTrue(vectors.last().leftName < -graph.locals)
            assertEquals(graph.rows.indexOf(vectors[2]) + 1, vectors.last().rightName)
        }
    }

    @Test
    fun deadVectorResultsDoNotEraseFaultsOrReorderStores() {
        val module = validatedModule {
            memories += Memory(MemoryType(Limits(1u, null)))
            types += FuncType(listOf(ValType.I32), emptyList())
            functions += Function(0, emptyList(), listOf(
                LocalGet(0), Simd.Memory(op(0), 0, 0, 4u), plain(0x4d), Instr.Drop(),
                LocalGet(0), Simd.Constant(9, -1), Simd.Memory(op(11), 0, 0, 0u),
            ))
        }
        for (cached in listOf(false, true)) {
            val graph = module.graph(cached)
            val memory = graph.rows.filter { it.opcode == ScalarOp.SIMD_MEMORY }
            assertEquals(listOf(1, 6), memory.map { it.pc })
            assertTrue(graph.rows.single { it.pc == 2 }.omitted)
            for (access in memory) {
                assertFalse(access.omitted)
                assertNotNull(access.recovery)
            }
            assertEquals(0, memory.last().left)
            assertTrue(memory.last().rightName > 0)
        }
    }
}
