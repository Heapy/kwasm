package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.Instance
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class WasiBindingTest {
    private fun module(contents: String) = Module.decode(WatComposer.compose("(module $contents)"))

    @Test
    fun failedInstantiationDoesNotRetainGuestRootsOrConsumeQuota() {
        val store = Store(StoreConfig(limits = ExecutionLimits(maxGcHeapBytes = 36L)))
        val body = """
            (type (array (mut i32)))
            (global (ref 0) (array.new_default 0 (i32.const 5)))
        """
        val valid = module("(memory 1) $body")
        val wasi = WasiPreview1()
        try {
            assertFailsWith<LinkException> { wasi.instantiate(store, module(body)) }
            assertEquals(0L, store.gcHeapStats().allocatedBytes)
            assertEquals(0L, store.gcHeapStats().liveBytes)
            val attached = wasi.instantiate(store, valid)
            wasi.attach(attached)
            assertFailsWith<SnapshotStateException> { wasi.instantiate(store, valid) }
            assertEquals(36L, store.gcHeapStats().liveBytes)
            assertEquals(1L, store.gcHeapStats().allocatedObjects)
        } finally {
            store.cancel()
        }
    }

    @Test
    fun sharedImportCannotWriteThroughAnUnrelatedCaller(): Unit = runBlocking {
        val module = module("""
            (import "wasi_snapshot_preview1" "args_sizes_get" (func (param i32 i32) (result i32)))
            (memory 1)
            (func (export "run") (result i32)
              i32.const 0 i32.const 4 call 0 drop i32.const 0 i32.load)
        """)
        val store = Store()
        val wasi = WasiPreview1(WasiConfig(arguments = listOf("sum", "42")))
        try {
            val caller = wasi.instantiate(store, module)
            val other = Instance(store, module, wasi.resolve(module))
            assertFailsWith<SnapshotStateException> { wasi.attach(other) }
            assertFailsWith<SnapshotStateException> { other.invoke("run") }
            assertEquals(0, caller.memories.single().loadByte(0))
            assertEquals(0, other.memories.single().loadByte(0))
            assertEquals(listOf(Value.I32(2)), caller.invoke("run"))
        } finally {
            store.cancel()
        }
    }

    @Test
    fun storeWideDescriptorConflictIsRejectedBeforeAllocatingMemory() {
        val store = Store()
        val guest = module("(memory 1)")
        val other = WasiPreview1().instantiate(store, guest)
        val id = "io.heapy.kwasm.wasi.preview1-descriptors"
        val descriptors = checkNotNull(store.hostSnapshotParticipant(id, other))
        val conflicting = Store()
        conflicting.registerHostSnapshotParticipant(descriptors)
        val wasi = WasiPreview1()
        try {
            assertFailsWith<SnapshotStateException> { wasi.instantiate(conflicting, guest) }
            assertEquals(0, conflicting.storageStats().memories)
            wasi.instantiate(store, guest)
            assertEquals(2, store.storageStats().memories)
        } finally {
            store.cancel()
            conflicting.cancel()
        }
    }

    @Test
    fun registrationFailureDoesNotPublishAnOwner(): Unit = runBlocking {
        val module = module("""
            (import "wasi_snapshot_preview1" "args_sizes_get" (func (param i32 i32) (result i32)))
            (memory 1)
            (func (export "run") (result i32) i32.const 0 i32.const 4 call 0)
        """)
        val store = Store()
        val wasi = WasiPreview1()
        try {
            val first = WasiPreview1().instantiate(store, module)
            assertFailsWith<SnapshotStateException> { wasi.attach(first) }
            val second = wasi.instantiate(store, module)
            assertEquals(listOf(Value.I32(0)), second.invoke("run"))
        } finally {
            store.cancel()
        }
    }
}
