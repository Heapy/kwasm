package io.heapy.kwasm.wasi

import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.StoreStatus
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.snapshot.SnapshotHooks
import io.heapy.kwasm.wat.WatComposer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WasiVectorReplayTest {
    @Test
    fun readKeepsTheTransferredPrefixAndStreamPosition(): Unit = exercise("fd_read")

    @Test
    fun writeDoesNotSendAcknowledgedBytesAgain(): Unit = exercise("fd_write")

    @Test
    fun positionedReadIncludesTheCompletedBytesInTheOffset(): Unit = exercise("fd_pread")

    @Test
    fun positionedWriteOnlyReplaysTheSuspendedVector(): Unit = exercise("fd_pwrite")

    @Test
    fun readUsesTheOriginalVectorsWhenTheirTableWasOverwritten(): Unit =
        exercise("fd_read", overlap = true)

    @Test
    fun failureAfterRestoredProgressStillReturnsTheTransferredCount(): Unit =
        exercise("fd_write", failOnResume = true)

    @Test
    fun restoreChecksTheDestinationLimitAndActualHostBinding(): Unit =
        exercise("fd_read", checkTargets = true)

    @Test
    fun twoMigrationsKeepStdoutInOrderAcrossEmptyVectors(): Unit = runBlocking {
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "wasi_snapshot_preview1" "fd_write" (func (param i32 i32 i32 i32) (result i32)))
              (memory 1)
              (func (export "run") (result i32)
                i32.const 1 i32.const 0 i32.const 4 i32.const 48 call 0))
        """.trimIndent()))
        val received = mutableListOf<Byte>()
        val file = TrackingFile(byteArrayOf())
        var snapshot: ByteArray? = null
        repeat(3) { round ->
            val blocked = CompletableDeferred<Unit>()
            val output = WasiOutput { bytes ->
                if (received.size > round) {
                    blocked.complete(Unit)
                    awaitCancellation()
                }
                received += bytes.single()
                1
            }
            val hooks = ResourceHooks(BlockingInput(), output, BufferWasiOutput(), SingleFileDirectory(file), file)
            val guest = WasiPreview1(WasiConfig(standardOutput = output)).instantiate(snapshotStore(), module)
            try {
                val memory = guest.memories.single()
                val saved = snapshot
                if (saved == null) {
                    memory.iovec(0, 32, 1)
                    memory.iovec(8, 33, 0)
                    memory.iovec(16, 33, 1)
                    memory.iovec(24, 34, 1)
                    memory.store(32, byteArrayOf(65, 66, 67))
                } else {
                    KwasmSnapshot.restore(saved, guest, hooks)
                }
                withTimeout(15_000) {
                    if (round == 2) {
                        assertEquals(listOf(i32(0)), guest.resume())
                        assertEquals(3u, memory.u32(48))
                    } else {
                        val job = async { if (saved == null) guest.invoke("run") else guest.resume() }
                        try {
                            blocked.await()
                            guest.store.awaitSnapshotCapturable()
                            snapshot = KwasmSnapshot.capture(guest, hooks)
                        } finally {
                            job.cancelAndJoin()
                        }
                    }
                }
            } finally {
                guest.store.cancel()
            }
        }
        assertEquals(listOf<Byte>(65, 66, 67), received)
    }

    private fun exercise(
        name: String,
        overlap: Boolean = false,
        failOnResume: Boolean = false,
        checkTargets: Boolean = false,
    ): Unit = runBlocking {
        val positioned = name.startsWith("fd_p")
        val read = name.endsWith("read")
        val start = if (positioned) 3L else 0L
        val module = Module.decode(WatComposer.compose("""
            (module
              (import "wasi_snapshot_preview1" "$name"
                (func (param i32 i32 i32 ${if (positioned) "i64" else ""} i32) (result i32)))
              (memory 1)
              (func (export "run") (result i32)
                i32.const 4 i32.const 0 i32.const 2
                ${if (positioned) "i64.const 3" else ""}
                i32.const 48 call 0))
        """.trimIndent()))
        val blocked = CompletableDeferred<Unit>()
        val sourceFile = object : WasiFileHandle by TrackingFile(byteArrayOf()) {
            private suspend fun begin(position: Long) {
                if (position == start) return
                assertEquals(start + 1, position)
                blocked.complete(Unit)
                awaitCancellation()
            }

            override suspend fun read(position: Long, maximumBytes: Int): ByteArray {
                begin(position)
                return byteArrayOf(65)
            }

            override suspend fun write(position: Long, bytes: ByteArray): Int {
                begin(position)
                assertContentEquals(byteArrayOf(65), bytes)
                return bytes.size
            }
        }
        val offsets = mutableListOf<Long>()
        val writes = mutableListOf<Byte>()
        val targetFile = object : WasiFileHandle by TrackingFile(byteArrayOf()) {
            override suspend fun read(position: Long, maximumBytes: Int): ByteArray {
                offsets += position
                return byteArrayOf(66)
            }

            override suspend fun write(position: Long, bytes: ByteArray): Int {
                offsets += position
                if (failOnResume) throw WasiFileSystemException(WasiErrno.IO)
                writes.addAll(bytes.asList())
                return bytes.size
            }
        }
        val directory = SingleFileDirectory(sourceFile)
        val wasi = WasiPreview1(WasiConfig(preopens = listOf(WasiPreopen("/data", directory))))
        val source = wasi.instantiate(snapshotStore(), module)
        val hooks = ResourceHooks(BlockingInput(), BufferWasiOutput(), BufferWasiOutput(), directory, targetFile)
        val firstBuffer = if (overlap) 8 else 32
        val bytes = try {
            val memory = source.memories.single()
            assertEquals(4, openFile(wasi, memory, "message.txt", write = !read))
            memory.iovec(0, firstBuffer, 1)
            memory.iovec(8, 33, 1)
            if (!read) memory.store(32, byteArrayOf(65, 66))
            withTimeout(15_000) {
                val job = async { source.invoke("run") }
                try {
                    blocked.await()
                    source.store.awaitSnapshotCapturable()
                    KwasmSnapshot.capture(source, hooks)
                } finally {
                    job.cancelAndJoin()
                }
            }
        } finally {
            source.store.cancel()
            wasi.close()
        }
        if (checkTargets) checkRestoreTargets(module, bytes, hooks)
        val exact = WasiLimits(maxDescriptors = 5, maxIovecs = 2, maxTransferBytes = 2)
        val targetWasi = WasiPreview1(WasiConfig(limits = exact))
        val target = targetWasi.instantiate(snapshotStore(), module)
        try {
            KwasmSnapshot.restore(bytes, target, hooks)
            assertContentEquals(bytes, KwasmSnapshot.capture(target, hooks))
            assertEquals(listOf(i32(0)), target.resume())
            assertEquals(listOf(start + 1), offsets)
            val memory = target.memories.single()
            val transferred = if (failOnResume) 1 else 2
            assertEquals(transferred.toUInt(), memory.u32(48))
            if (read) {
                assertContentEquals(byteArrayOf(65), memory.load(firstBuffer.toLong(), 1))
                assertContentEquals(byteArrayOf(66), memory.load(33, 1))
            } else {
                assertEquals(if (failOnResume) emptyList() else listOf<Byte>(66), writes)
            }
            assertEquals(0, call(targetWasi, "fd_tell", i32(4), i32(56)))
            assertEquals(if (positioned) 0uL else transferred.toULong(), memory.u64(56))
        } finally {
            target.store.cancel()
            targetWasi.close()
        }
    }

    private suspend fun checkRestoreTargets(module: Module, bytes: ByteArray, hooks: ResourceHooks) {
        val noResources = object : SnapshotHooks by hooks, WasiSnapshotResourceHooks by hooks {
            override fun rehydrateInput(fd: Int, key: ByteArray): WasiInput =
                error("a rejected snapshot must not rehydrate descriptor $fd")
        }
        for (limits in listOf(
            WasiLimits(maxDescriptors = 4),
            WasiLimits(maxIovecs = 1),
            WasiLimits(maxTransferBytes = 1),
        )) {
            val limited = WasiPreview1(WasiConfig(limits = limits))
            val guest = limited.instantiate(snapshotStore(), module)
            try {
                assertFailsWith<SnapshotFormatException> { KwasmSnapshot.restore(bytes, guest, noResources) }
                assertEquals(StoreStatus.Idle, guest.store.status.value)
                assertEquals(0u, guest.memories.single().u32(0))
            } finally {
                guest.store.cancel()
                limited.close()
            }
        }

        val wrongWasi = WasiPreview1()
        val wrong = Instance.instantiate(
            snapshotStore(),
            module,
            ResolvedImports(functions = listOf(wrongWasi.hostImport("fd_write"))),
        ).also(wrongWasi::attach)
        try {
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.restore(bytes, wrong, noResources) }
            assertEquals(StoreStatus.Idle, wrong.store.status.value)
            assertEquals(0u, wrong.memories.single().u32(0))
        } finally {
            wrong.store.cancel()
            wrongWasi.close()
        }
    }
}
