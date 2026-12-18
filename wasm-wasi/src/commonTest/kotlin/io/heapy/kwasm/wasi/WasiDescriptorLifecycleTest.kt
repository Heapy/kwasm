package io.heapy.kwasm.wasi

import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class WasiDescriptorLifecycleTest {
    @Test
    fun processExitLeavesFileCleanupToTheHostWithoutCancellingOtherInstances(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "wasi_snapshot_preview1" "proc_exit" (func (param i32)))
              (memory 1)
              (func (export "run") i32.const 5 call 0))
        """.trimIndent()))
        val file = TrackingFile(byteArrayOf())
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/data", SingleFileDirectory(file)))))
        val store = snapshotStore()
        val other = WasiPreview1()
        try {
            val guest = wasi.instantiate(store, module)
            val sibling = other.instantiate(store, module)
            openFile(wasi, guest.memories.single(), "message.txt")
            assertEquals(5u, assertFailsWith<WasiProcessExit> { guest.invoke("run") }.exitCode)
            wasi.close()
            wasi.close()
            assertEquals(1, file.closeCalls)
            assertFailsWith<SnapshotStateException> { guest.invoke("run") }
            assertFailsWith<SnapshotStateException> { wasi.attach(guest) }
            assertFailsWith<SnapshotStateException> { wasi.instantiate(store, module) }
            assertFailsWith<SnapshotStateException> { wasi.hostImport("proc_exit") }
            assertEquals(5u, assertFailsWith<WasiProcessExit> { sibling.invoke("run") }.exitCode)
        } finally {
            store.cancel()
            wasi.close()
            other.close()
        }
    }

    @Test
    fun cleanupFinishesInACancelledCallerAndAttemptsEveryFileExactlyOnce(): Unit = runBlocking {
        val calls = mutableListOf<Int>()
        var index = 0
        val directory = object : WasiDirectory {
            override suspend fun open(path: String, options: WasiPathOpenOptions): WasiOpenedResource {
                val id = index++
                return WasiOpenedFile(object : WasiFileHandle by TrackingFile(byteArrayOf()) {
                    override suspend fun close() {
                        yield()
                        currentCoroutineContext().ensureActive()
                        calls += id
                        if (id == 1 || id == 2) error("file $id")
                    }
                })
            }
        }
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/data", directory))))
        val guest = wasi.instantiate(snapshotStore(), blockingReadModule())
        try {
            val memory = guest.memories.single()
            repeat(4) { openFile(wasi, memory, "file$it") }
            assertEquals(0, call(wasi, "fd_close", i32(4)))
            var failure: Throwable? = null
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    failure = runCatching { wasi.close() }.exceptionOrNull()
                }
            }
            job.cancelAndJoin()
            wasi.close()
            assertEquals(listOf(0, 1, 2, 3), calls)
            assertEquals("file 1", failure?.message)
            assertEquals("file 2", failure?.suppressedExceptions?.single()?.message)
        } finally {
            guest.store.cancel()
            wasi.close()
        }
    }

    @Test
    fun anInterruptedCloseKeepsOwnershipUntilTheBackendCanReleaseTheFile(): Unit = runBlocking {
        val table = WasiDescriptorTable(WasiConfig())
        var attempts = 0
        val file = object : WasiFileHandle by TrackingFile(byteArrayOf()) {
            override suspend fun close() {
                if (++attempts == 1) throw CancellationException("before closing")
            }
        }
        val descriptor = FileDescriptor(file, 0uL, 0uL, 0)
        val fd = table.open { descriptor }
        assertFailsWith<CancellationException> { table.close(fd) }
        assertSame(descriptor, table.getOrNull(fd))
        table.close(fd)
        assertEquals(2, attempts)
        assertEquals(null, table.getOrNull(fd))
    }

    @Test
    fun aSuspendedCloseRemainsReplayableUntilTheHostFinishes(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "wasi_snapshot_preview1" "fd_close" (func (param i32) (result i32)))
              (memory 1)
              (func (export "run") (result i32) i32.const 4 call 0))
        """.trimIndent()))
        var attempts = 0
        val file = object : WasiFileHandle by TrackingFile(byteArrayOf()) {
            override suspend fun close() {
                if (++attempts == 1) awaitCancellation()
            }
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
                    assertFailsWith<IllegalStateException> { wasi.close() }
                    KwasmSnapshot.capture(source, hooks)
                } finally {
                    job.cancelAndJoin()
                }
                KwasmSnapshot.restore(bytes, target, hooks)
                assertFailsWith<IllegalStateException> { targetWasi.close() }
                assertEquals(listOf(i32(WasiErrno.SUCCESS.code)), target.resume())
                assertEquals(1, restoredFile.closeCalls)
                assertEquals(WasiErrno.BADF.code, call(targetWasi, "fd_close", i32(4)))

                val abandoned = WasiPreview1()
                val pending = abandoned.instantiate(snapshotStore(), module)
                val unused = TrackingFile(byteArrayOf())
                try {
                    val resources = ResourceHooks(BlockingInput(), BufferWasiOutput(), BufferWasiOutput(), directory, unused)
                    KwasmSnapshot.restore(bytes, pending, resources)
                } finally {
                    pending.store.cancel()
                    abandoned.close()
                }
                assertEquals(1, unused.closeCalls)
            }
        } finally {
            source.store.cancel()
            target.store.cancel()
            wasi.close()
            targetWasi.close()
        }
        assertEquals(2, attempts)
        assertEquals(1, restoredFile.closeCalls)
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
