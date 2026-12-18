package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.ModuleBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class SnapshotValuesTest {
    @Test
    fun snapshotRangesCompareOnlyTheRequestedBytes() {
        val input = ByteArray(4193) { (it * 31).toByte() }
        for (start in listOf(0, 1, 13, 97, input.size)) {
            for (size in listOf(0, 1, 7, 8, 15, 16, 63, 64, 65, 4096, input.size - start)) {
                if (size > input.size - start) continue
                val expected = input.copyOfRange(start, start + size)
                assertEquals(true, snapshotRangeMatches(input, start, expected))
                if (size == 0) continue
                for (i in listOf(0, size / 2, size - 1)) {
                    val changed = expected.copyOf()
                    changed[i] = (changed[i].toInt() xor 1).toByte()
                    assertEquals(false, snapshotRangeMatches(input, start, changed))
                }
            }
        }
    }

    @Test
    fun capturedCollectionsCannotBeEditedThroughMutableCasts() {
        val refs = mutableListOf<Value.Ref>(Value.NULL_EXTERN, Value.Ref.I31(3))
        val table = RuntimeTableSnapshot(refs)
        val memories = MutableList(2) { RuntimeMemorySnapshot(byteArrayOf(it.toByte())) }
        val tables = mutableListOf(table, table)
        val dropped = mutableListOf(false, false)
        val elements = mutableMapOf(0 to table, 1 to table)
        val snapshot = RuntimeInstanceSnapshot(
            memories, tables, emptyList(), dropped, dataPayloads = emptyList(), elementValues = elements,
        )
        memories.clear()
        tables.clear()
        dropped.clear()
        elements.clear()
        refs.clear()

        tryClear(snapshot.memories)
        tryClear(snapshot.tables)
        tryClear(snapshot.elementSegmentsDropped)
        tryClear(table.values())
        try {
            (snapshot.elementValues as? MutableMap<*, *>)?.clear()
        } catch (_: UnsupportedOperationException) {}
        assertEquals(2, snapshot.memories.size)
        assertEquals(2, snapshot.tables.size)
        assertEquals(listOf(false, false), snapshot.elementSegmentsDropped)
        assertEquals(setOf(0, 1), snapshot.elementValues.keys)
        assertEquals(listOf(Value.NULL_EXTERN, Value.Ref.I31(3)), table.values())
    }

    // Some Kotlin collections expose mutators that throw when invoked.
    private fun tryClear(values: List<*>) {
        try {
            (values as? MutableList<*>)?.clear()
        } catch (_: UnsupportedOperationException) {}
    }

    @Test
    fun scalarListsAreIsolatedFromBothTheirSourceAndTheirReaders() {
        val expected = listOf(Value.I32(1), Value.F64(-0.0), Value.Ref.I31(-7))
        val values = expected.toMutableList()
        val instance = RuntimeInstanceSnapshot(emptyList(), emptyList(), values, emptyList(), emptyList())
        val frame = RuntimeFrameSnapshot(0, values, 0, emptyList())
        val pending = RuntimePendingImportSnapshot(0, values)
        val state = RuntimeStoreSnapshot(instance, values, listOf(frame), pending, 0, 1)
        values.clear()
        repeat(2) {
            for (list in listOf(frame.locals(), pending.arguments(), state.valueStack(), instance.globals())) {
                assertEquals(expected, list)
                tryClear(list)
            }
        }
    }

    @Test
    fun vectorsAreCopiedOnInputAndEveryReadWithoutCloningHostPayloads() {
        val raw = ByteArray(16) { it.toByte() }
        val expected = raw.copyOf()
        val handle = Any()
        val values = mutableListOf<Value>(Value.V128(raw), Value.Ref.Host(handle))
        val instance = RuntimeInstanceSnapshot(emptyList(), emptyList(), values, emptyList(), emptyList())
        val frame = RuntimeFrameSnapshot(0, values, 0, emptyList())
        val pending = RuntimePendingImportSnapshot(0, values)
        val state = RuntimeStoreSnapshot(instance, values, listOf(frame), pending, 0, 1)
        raw.fill(42)
        values.clear()
        repeat(2) {
            for (list in listOf(frame.locals(), pending.arguments(), state.valueStack(), instance.globals())) {
                val vector = list[0] as Value.V128
                assertContentEquals(expected, vector.bytes)
                vector.bytes.fill(99)
                assertSame(handle, (list[1] as Value.Ref.Host).value)
            }
        }
    }

    @Test
    fun resolvingDetachedFunctionsDoesNotChangeTheSnapshotOrOtherInstances() {
        val module = ModuleBuilder().apply {
            types += FuncType(emptyList(), emptyList())
            repeat(2) { functions += Function(0, emptyList(), emptyList()) }
        }.build(byteArrayOf(0, 0x61, 0x73, 0x6d, 1, 0, 0, 0))
        val first = Instance(Store(), module, ResolvedImports())
        val second = Instance(Store(), module, ResolvedImports())
        val refs = listOf(Value.Ref.Func(0), Value.NULL_FUNC, Value.Ref.Func(1, first))
        val table = RuntimeTableSnapshot(refs)
        val frame = RuntimeFrameSnapshot(0, refs, 0, emptyList())
        for (owner in listOf(first, second, first)) {
            for (values in listOf(frame.locals(owner), table.values(owner))) {
                assertSame(owner, (values[0] as Value.Ref.Func).owner)
                assertNull((values[1] as Value.Ref.Func).owner)
                assertSame(first, (values[2] as Value.Ref.Func).owner)
            }
            assertEquals(refs, table.values())
            assertEquals(refs, frame.locals())
        }
    }
}
