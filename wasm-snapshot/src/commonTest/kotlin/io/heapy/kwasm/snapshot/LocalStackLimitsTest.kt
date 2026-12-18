package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LocalStackLimitsTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "host" "wait" (func (result i32)))
          (func (param i32) (result i32) (local i32)
            local.get 0 i32.const 0 call 0 i32.add i32.add)
          (func (export "run") (result i32) (local i32 i32)
            i32.const 40 call 1))
    """.trimIndent()))

    private fun store(limit: Int) = Store(StoreConfig(
        canonicalizeNaNs = true,
        limits = ExecutionLimits(maxLocalStackSlots = limit),
    ))

    private fun imports(park: Boolean = false) = ResolvedImports(
        functions = listOf(HostImport(module.functionType(0)) {
            if (park) awaitCancellation()
            listOf(Value.I32(2))
        }),
    )

    private suspend fun <T> parked(capture: (Instance) -> T): T = withTimeout(30_000L) {
        val source = Instance(store(4), module, imports(park = true))
        val invocation = async { source.invoke("run") }
        try {
            source.store.awaitSnapshotCapturable()
            capture(source)
        } finally {
            invocation.cancelAndJoin()
        }
    }

    @Test
    fun wireLimitAppliesToAllFramesBeforeLocalsAreAllocated(): Unit = runBlocking {
        val bytes = parked { KwasmSnapshot.capture(it) }
        assertEquals(listOf(Value.I32(42)), KwasmSnapshot.restore(bytes, module, store(4), imports()).resume())
        val target = Instance(store(3), module, imports())
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, target) }
        assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, module, store(5), imports()) }

        val encodedLimit = sectionPayloadOffset(bytes, 1) + 12
        assertEquals(4, bytes[encodedLimit].toInt())
        val forged = bytes.copyOf().apply { this[encodedLimit] = 3 }
        assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(forged, target) }
    }

    @Test
    fun frameAndOperandLimitsAreCheckedBeforeStackDecoding(): Unit = runBlocking {
        val bytes = parked { KwasmSnapshot.capture(it) }
        val configuration = sectionPayloadOffset(bytes, 1)
        for (offset in listOf(configuration, configuration + 4)) {
            val invalid = bytes.copyOf().apply { fill(0, offset, offset + 4) }
            assertFailsWith<SnapshotFormatException> { SnapshotBinary.decode(invalid, null, SnapshotLimits()) }
        }
        // A limit of one is valid in isolation, but too small for each of these stacks.
        for (offset in listOf(configuration, configuration + 4, configuration + 12)) {
            val invalid = bytes.copyOf().apply {
                fill(0, offset, offset + 4)
                this[offset] = 1
            }
            assertFailsWith<SnapshotFormatException> { SnapshotBinary.decode(invalid, null, SnapshotLimits()) }
        }
    }

    @Test
    fun runtimeRestoreAndEncodingCheckTheAggregateBeforeInstallingFrames(): Unit = runBlocking {
        val state = parked { it.store.captureSnapshotState(it) }
        val target = Instance(store(3), module, imports())
        assertFailsWith<SnapshotStateException> { target.store.restoreSnapshotState(target, state) }
        val error = assertFailsWith<SnapshotStateException> {
            SnapshotBinary.encode(target, target.store, state, null, SnapshotLimits(), preCapturedHostStates = emptyList())
        }
        assertContains(error.message.orEmpty(), "local stack exceeds limit 3")
        val exact = Instance(store(4), module, imports())
        exact.store.restoreSnapshotState(exact, state)
        assertEquals(listOf(Value.I32(42)), exact.resume())
    }
}
