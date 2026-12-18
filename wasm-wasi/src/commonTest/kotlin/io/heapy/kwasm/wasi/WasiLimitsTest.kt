package io.heapy.kwasm.wasi

import io.heapy.kwasm.MemoryInstance
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class WasiLimitsTest {
    @Test
    fun processMustAccommodateItsInitialCapabilities() {
        assertFailsWith<IllegalArgumentException> { WasiLimits(maxDescriptors = 2) }
        assertFailsWith<IllegalArgumentException> { WasiLimits(maxDescriptors = 65_537) }
        assertFailsWith<IllegalArgumentException> { WasiLimits(maxTransferBytes = -1) }
        assertFailsWith<IllegalArgumentException> { WasiLimits(maxPollSubscriptions = -1) }
        val config = WasiConfig(
            preopens = listOf(WasiPreopen("/", InMemoryFileSystem().root)),
            limits = WasiLimits(maxDescriptors = 3),
        )
        assertFailsWith<IllegalArgumentException> { WasiPreview1(config) }
    }

    @Test
    fun aFullTableRejectsCreationAndTruncationBeforeTheyAffectTheFilesystem(): Unit = runBlocking {
        val fs = InMemoryFileSystem()
        fs.writeFile("original", byteArrayOf(42))
        val config = WasiConfig(
            preopens = listOf(WasiPreopen("/", fs.root)),
            limits = WasiLimits(maxDescriptors = 5, maxPathBytes = 8),
        )
        process(config) { wasi, memory ->
            suspend fun open(path: String, flags: Int = 0): Int {
                val bytes = path.encodeToByteArray()
                memory.store(64, bytes)
                return call(
                    wasi, "path_open", i32(3), i32(0), i32(64), i32(bytes.size), i32(flags),
                    i64(WasiRights.FD_WRITE.toLong()), i64(0), i32(0), i32(96),
                )
            }

            assertEquals(WasiErrno.NAMETOOLONG.code, open("long-name"))
            assertEquals(WasiErrno.NOENT.code, open("missing"))
            assertEquals(0, open("original"))
            assertEquals(4u, memory.u32(96))
            memory.storeI32(96, 123)
            assertEquals(WasiErrno.MFILE.code, open("another", WasiOpenFlags.CREATE))
            assertFalse(fs.exists("another"))
            assertEquals(WasiErrno.MFILE.code, open("original", WasiOpenFlags.TRUNCATE))
            assertContentEquals(byteArrayOf(42), fs.readFile("original"))
            assertEquals(123u, memory.u32(96))

            assertEquals(0, call(wasi, "fd_renumber", i32(4), i32(1)))
            assertEquals(0, open("another", WasiOpenFlags.CREATE))
            assertTrue(fs.exists("another"))
            assertEquals(4u, memory.u32(96))
            assertEquals(0, call(wasi, "fd_close", i32(4)))
            assertEquals(0, open("original", WasiOpenFlags.TRUNCATE))
            assertEquals(0, fs.readFile("original").size)
        }
    }

    @Test
    fun transferBudgetIncludesAllVectorsBeforeTheFirstHostCall(): Unit = runBlocking {
        val output = BufferWasiOutput()
        var fills = 0
        val config = WasiConfig(
            standardInput = ByteArrayWasiInput(byteArrayOf(1, 2, 3)),
            standardOutput = output,
            random = WasiRandom { fills++ },
            limits = WasiLimits(maxTransferBytes = 3, maxIovecs = 2),
        )
        process(config) { wasi, memory ->
            suspend fun transfer(name: String, fd: Int, count: Int = 2): Int =
                call(wasi, name, i32(fd), i32(0), i32(count), i32(16))
            memory.iovec(0, 64, 2)
            memory.iovec(8, 66, 2)
            memory.storeI32(16, 123)
            assertEquals(WasiErrno.INVAL.code, transfer("fd_read", 0, 3))
            assertEquals(WasiErrno.TOOBIG.code, transfer("fd_read", 0))
            assertEquals(WasiErrno.TOOBIG.code, transfer("fd_write", 1))
            assertEquals(WasiErrno.TOOBIG.code, call(wasi, "random_get", i32(64), i32(4)))
            assertEquals(0, fills)
            assertEquals(0, output.size)
            assertEquals(123u, memory.u32(16))
            assertEquals(0u, memory.u32(64))
            memory.iovec(8, 66, 1)
            assertEquals(0, transfer("fd_read", 0))
            assertEquals(3u, memory.u32(16))
            assertEquals(0, transfer("fd_write", 1))
            assertContentEquals(byteArrayOf(1, 2, 3), output.bytes())
            assertEquals(0, call(wasi, "random_get", i32(64), i32(3)))
            assertEquals(1, fills)
        }
    }

    @Test
    fun subscriptionLimitPrecedesGuestAccessAndEventAllocation(): Unit = runBlocking {
        process(WasiConfig(limits = WasiLimits(maxPollSubscriptions = 1))) { wasi, memory ->
            suspend fun poll(count: Int): Int = call(wasi, "poll_oneoff", i32(0), i32(128), i32(count), i32(96))
            memory.storeByte(8, 2) // FD_WRITE
            memory.storeI32(16, 1)
            memory.storeI32(96, 123)
            assertEquals(WasiErrno.INVAL.code, poll(Int.MAX_VALUE))
            assertEquals(WasiErrno.INVAL.code, poll(2))
            assertEquals(123u, memory.u32(96))
            assertEquals(0, poll(1))
            assertEquals(1u, memory.u32(96))
        }
    }

    private suspend fun process(config: WasiConfig, block: suspend (WasiPreview1, MemoryInstance) -> Unit) {
        val wasi = WasiPreview1(config)
        val store = snapshotStore()
        try {
            block(wasi, wasi.instantiate(store, blockingReadModule()).memories.single())
        } finally {
            store.cancel()
            wasi.close()
        }
    }
}
