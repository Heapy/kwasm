package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExecutionListener
import io.heapy.kwasm.Instance
import io.heapy.kwasm.RuntimeHostSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.Value
import io.heapy.kwasm.snapshot.KwasmSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WasiTransferStateTest {
    @Test
    fun abortBeforeHostEntryCannotDonateItsVectorsToAnIdenticalCall(): Unit = runBlocking {
        val module = blockingReadModule()
        val source = WasiPreview1(WasiConfig(standardInput = BlockingInput())).instantiate(snapshotStore(), module)
        val file = TrackingFile(byteArrayOf())
        val hooks = ResourceHooks(
            ByteArrayWasiInput(byteArrayOf(73)),
            BufferWasiOutput(),
            BufferWasiOutput(),
            SingleFileDirectory(file),
            file,
        )
        val bytes = try {
            source.memories.single().iovec(0, 32, 1)
            withTimeout(15_000) {
                val job = async { source.invoke("run") }
                try {
                    source.store.awaitSnapshotCapturable()
                    KwasmSnapshot.capture(source, hooks)
                } finally {
                    job.cancelAndJoin()
                }
            }
        } finally {
            source.store.cancel()
        }
        var abort = true
        val listener = object : ExecutionListener {
            override fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {
                if (abort && functionIndex == 0) error("stop before replay")
            }
        }
        val store = Store(StoreConfig(canonicalizeNaNs = true, listener = listener))
        try {
            val guest = WasiPreview1().instantiate(store, module)
            KwasmSnapshot.restore(bytes, guest, hooks)
            assertFailsWith<IllegalStateException> { guest.resume() }
            assertEquals(StoreStatus.Idle, store.status.value)
            abort = false
            val memory = guest.memories.single()
            memory.iovec(0, 64, 1)
            assertEquals(listOf(i32(0)), guest.invoke("run"))
            assertEquals(0, memory.loadByte(32))
            assertEquals(73, memory.loadByte(64))
        } finally {
            store.cancel()
        }
    }

    @Test
    fun vectorChecksPrecedeResourceLookupAndUseTheRestoredMemorySize(): Unit = runBlocking {
        val module = blockingReadModule()
        val source = WasiPreview1(WasiConfig(standardInput = BlockingInput())).instantiate(snapshotStore(), module)
        val file = TrackingFile(byteArrayOf())
        val hooks = ResourceHooks(
            ByteArrayWasiInput(byteArrayOf(91)),
            BufferWasiOutput(),
            BufferWasiOutput(),
            SingleFileDirectory(file),
            file,
        )
        val (snapshot, host) = try {
            val memory = source.memories.single()
            assertEquals(1, memory.grow(1))
            memory.iovec(0, 70_000, 1)
            withTimeout(15_000) {
                val job = async { source.invoke("run") }
                try {
                    source.store.awaitSnapshotCapturable()
                    source.store.captureSnapshotState(source) { state ->
                        state to source.store.captureHostSnapshotState(source, hooks).single()
                    }
                } finally {
                    job.cancelAndJoin()
                }
            }
        } finally {
            source.store.cancel()
        }
        val state = WasiSnapshotStateCodec.decode(host.payload(), WasiLimits(maxIovecs = 1))
        val target = WasiPreview1().instantiate(snapshotStore(), module)
        try {
            fun reject(transfer: WasiTransfer, descriptors: List<WasiSnapshotDescriptor> = state.descriptors) {
                val payload = WasiSnapshotStateCodec.encode(descriptors, transfer)
                val altered = RuntimeHostSnapshot(host.participantId, payload)
                // No hooks. A resource lookup before validation would raise SnapshotStateException.
                assertFailsWith<SnapshotFormatException> {
                    target.store.restoreSnapshotState(target, snapshot, listOf(altered))
                }
                assertEquals(StoreStatus.Idle, target.store.status.value)
                assertEquals(1uL, target.memories.single().sizeInPages)
            }

            val valid = checkNotNull(state.transfer)
            reject(WasiTransfer(VectorOperation.Read, valid.vectors, next = 1))
            reject(WasiTransfer(VectorOperation.Read, longArrayOf(0)))
            reject(WasiTransfer(VectorOperation.Read, longArrayOf(-1)))
            reject(WasiTransfer(VectorOperation.Read, longArrayOf((1L shl 32) or 131_072L)))
            reject(WasiTransfer(VectorOperation.Read, valid.vectors + valid.vectors))
            reject(valid, state.descriptors.filterNot { it.fd == 0 })
            reject(valid, state.descriptors.map { if (it.fd == 0) it.copy(rightsBase = 0uL) else it })

            target.store.restoreSnapshotState(target, snapshot, listOf(host), hooks)
            assertEquals(listOf(i32(0)), target.resume())
            assertEquals(91, target.memories.single().loadByte(70_000))
        } finally {
            target.store.cancel()
        }
    }

    @Test
    fun vectorCountsAreBoundedBeforeAllocation() {
        val bytes = WasiSnapshotStateCodec.encode(emptyList(), WasiTransfer(VectorOperation.Write, longArrayOf(0)))
        val truncated = bytes.copyOf(bytes.size - 1)
        assertFailsWith<SnapshotFormatException> { WasiSnapshotStateCodec.decode(truncated, WasiLimits(maxIovecs = Int.MAX_VALUE)) }
        assertFailsWith<SnapshotFormatException> { WasiSnapshotStateCodec.decode(bytes + 0.toByte(), WasiLimits(maxIovecs = 1)) }
        assertFailsWith<SnapshotFormatException> { WasiSnapshotStateCodec.decode(bytes, WasiLimits(maxIovecs = 0)) }
    }
}
