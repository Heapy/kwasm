package io.heapy.kwasm.snapshot

import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class DataSegmentSnapshotTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "park" (func))
          (memory 1)
          (data (i32.const 5) "abc")
          (data "abc")
          (data "")
          (data "xyz")
          (func (export "drop") (data.drop 1))
          (func (export "park") (call 0))
          (func (export "read") (result i32)
            (memory.init 1 (i32.const 0) (i32.const 0) (i32.const 3))
            (memory.init 3 (i32.const 3) (i32.const 2) (i32.const 1))
            (i32.load (i32.const 0))))
    """.trimIndent()))

    private fun instance(park: Boolean = false) = Instance(
        Store(StoreConfig(canonicalizeNaNs = true)),
        module,
        ResolvedImports(functions = listOf(HostImport(module.functionType(0)) {
            if (park) awaitCancellation()
            emptyList()
        })),
    )

    private suspend fun capture(
        dropped: Boolean = false,
        limits: SnapshotLimits = SnapshotLimits(),
    ): ByteArray = withTimeout(30_000L) {
        val source = instance(park = true)
        if (dropped) source.invoke("drop")
        coroutineScope {
            val invocation = async { source.invoke("park") }
            try {
                source.store.awaitSnapshotCapturable()
                KwasmSnapshot.capture(source, limits = limits)
            } finally {
                invocation.cancelAndJoin()
            }
        }
    }

    @Test
    fun liveAndDroppedSegmentsRoundTripWithoutSharingMutableBytes(): Unit = runBlocking {
        val bytes = capture()
        val target = instance()
        target.invoke("drop")
        KwasmSnapshot.restore(bytes, target)
        assertContentEquals(bytes, KwasmSnapshot.capture(target))
        val data = sectionPayloadOffset(bytes, 8) + 8
        bytes[data + 16] = 0
        module.dataSegments[1].init.fill(0)
        assertEquals(emptyList(), target.resume())
        assertEquals(listOf(Value.I32(0x7a636261)), target.invoke("read"))
        assertEquals(97, target.memories[0].borrowBytes()[5].toInt())

        KwasmSnapshot.restore(capture(dropped = true), target)
        assertEquals(emptyList(), target.resume())
        assertEquals(TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS, assertFailsWith<WasmTrap> { target.invoke("read") }.kind)
        assertEquals(listOf(Value.I32(0x7a636261)), instance().invoke("read"))
    }

    @Test
    fun anActiveSegmentCannotBeRevivedEvenByTheExactModulePayload(): Unit = runBlocking {
        val bytes = capture()
        val data = sectionPayloadOffset(bytes, 8) + 8
        // Exchange [empty, "abc"] for ["abc", empty]. Both segments have identical source bytes.
        assertEquals(0, bytes[data].toInt())
        assertEquals(3, bytes[data + 8].toInt())
        bytes[data] = 3
        bytes.copyInto(bytes, data + 8, data + 16, data + 19)
        bytes.fill(0, data + 11, data + 19)
        val target = instance()
        target.memories[0].borrowBytes()[1] = 7
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertEquals(7, target.memories[0].borrowBytes()[1].toInt())
        assertEquals(listOf(Value.I32(0x7a636261)), target.invoke("read"))
    }

    @Test
    fun segmentCountsAndPayloadLengthsUseTheSameLimitsInBothDirections(): Unit = runBlocking {
        val exact = SnapshotLimits(maxSegments = 4, maxBlobBytes = 3)
        val bytes = capture(limits = exact)
        val target = instance()
        for (limit in listOf(exact.copy(maxSegments = 3), exact.copy(maxBlobBytes = 2))) {
            assertFailsWith<SnapshotStateException> { capture(limits = limit) }
            assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(bytes, target, limits = limit) }
        }
        KwasmSnapshot.restore(bytes, target, limits = exact)
        assertContentEquals(bytes, KwasmSnapshot.capture(target, limits = exact))
        assertEquals(emptyList(), target.resume())
    }
}
