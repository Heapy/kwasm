package io.heapy.kwasm.wasi

import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WasiDescriptorLifecycleTest {
    @Test
    fun aSuspendedCloseRemainsReplayableUntilTheHostFinishes(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "wasi_snapshot_preview1" "fd_close" (func (param i32) (result i32)))
              (memory 1)
              (func (export "run") (result i32) i32.const 4 call 0))
        """.trimIndent()))
        val file = object : WasiFileHandle by TrackingFile(byteArrayOf()) {
            override suspend fun close(): Unit = awaitCancellation()
        }
        val directory = SingleFileDirectory(file)
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/data", directory))))
        val source = wasi.instantiate(snapshotStore(), module)
        val restoredFile = TrackingFile(byteArrayOf())
        val hooks = ResourceHooks(BlockingInput(), BufferWasiOutput(), BufferWasiOutput(), directory, restoredFile)
        val targetWasi = WasiPreview1()
        val target = targetWasi.instantiate(snapshotStore(), module)
        try {
            assertEquals(4, openFile(wasi, source.memories.single(), "message.txt"))
            withTimeout(15_000) {
                val job = async { source.invoke("run") }
                val bytes = try {
                    source.store.awaitSnapshotCapturable()
                    KwasmSnapshot.capture(source, hooks)
                } finally {
                    job.cancelAndJoin()
                }
                KwasmSnapshot.restore(bytes, target, hooks)
                assertEquals(listOf(i32(WasiErrno.SUCCESS.code)), target.resume())
                assertEquals(1, restoredFile.closeCalls)
                assertEquals(WasiErrno.BADF.code, call(targetWasi, "fd_close", i32(4)))
            }
        } finally {
            source.store.cancel()
            target.store.cancel()
        }
    }

    @Test
    fun reducedRightsAndChangedFlagsMakeARestoreTargetNonPristine(): Unit = runBlocking {
        val module = blockingReadModule()
        val source = WasiPreview1(WasiConfig(standardInput = BlockingInput())).instantiate(snapshotStore(), module)
        val file = TrackingFile(byteArrayOf())
        val hooks = ResourceHooks(BlockingInput(), BufferWasiOutput(), BufferWasiOutput(), SingleFileDirectory(file), file)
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
        for (rights in listOf(true, false)) {
            val wasi = WasiPreview1()
            val guest = wasi.instantiate(snapshotStore(), module)
            try {
                val errno = if (rights) {
                    call(wasi, "fd_fdstat_set_rights", i32(0), i64(0), i64(0))
                } else {
                    call(wasi, "fd_fdstat_set_flags", i32(0), i32(WasiFdFlags.NONBLOCK))
                }
                assertEquals(0, errno)
                val failure = assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, guest, hooks) }
                assertTrue(failure.message.orEmpty().contains("pristine"))
                assertEquals(StoreStatus.Idle, guest.store.status.value)
                assertEquals(0, call(wasi, "fd_fdstat_get", i32(0), i32(0)))
                val memory = guest.memories.single()
                if (rights) assertEquals(0uL, memory.u64(8)) else assertEquals(WasiFdFlags.NONBLOCK, memory.u16(2))
            } finally {
                guest.store.cancel()
            }
        }
    }

    @Test
    fun supportedNamesCannotChangeAnotherProcessesImportCatalog() {
        val names = WasiPreview1().supportedImports
        if (names is MutableSet<*>) {
            try {
                names.remove("sched_yield")
            } catch (_: UnsupportedOperationException) {
                // Some platforms already expose an unmodifiable collection.
            }
        }
        val other = WasiPreview1()
        assertTrue("sched_yield" in other.supportedImports)
        other.hostImport("sched_yield")
    }
}
