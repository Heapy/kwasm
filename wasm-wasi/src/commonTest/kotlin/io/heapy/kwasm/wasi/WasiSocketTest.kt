package io.heapy.kwasm.wasi

import io.heapy.kwasm.*
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.snapshot.KwasmSnapshot
import io.heapy.kwasm.wat.WatComposer
import kotlinx.coroutines.*
import kotlin.test.*

class WasiSocketTest {
    private val module = Module.decode(WatComposer.compose("""
        (module
          (import "wasi_snapshot_preview1" "sock_accept" (func (param i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "sock_recv" (func (param i32 i32 i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "sock_send" (func (param i32 i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "sock_shutdown" (func (param i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "proc_raise" (func (param i32) (result i32)))
          (import "wasi_snapshot_preview1" "poll_oneoff" (func (param i32 i32 i32 i32) (result i32)))
          (memory 1)
          (func (export "echo") (result i32)
            i32.const 3 i32.const 4 i32.const 16 call 0 if unreachable end
            i32.const 16 i32.load i32.const 0 i32.const 2 i32.const 3 i32.const 20 i32.const 24
            call 1 if unreachable end
            i32.const 16 i32.load i32.const 0 i32.const 2 i32.const 0 i32.const 28
            call 2 if unreachable end
            i32.const 16 i32.load i32.const 3 call 3 if unreachable end
            i32.const 28 i32.load)
          (func (export "raise") (param i32) (result i32) local.get 0 call 4)
          (func (export "wait") (result i32) i32.const 64 i32.const 128 i32.const 1 i32.const 32 call 5))
    """.trimIndent()))

    private open class Socket(override val kind: WasiSocketKind = WasiSocketKind.Stream) : WasiSocket {
        var closes = 0
        override fun ready(write: Boolean): WasiSocketReady? = null
        override suspend fun close() { closes++ }
    }

    private suspend fun process(
        vararg grants: WasiSocketGrant,
        limits: WasiLimits = WasiLimits(),
        test: suspend (WasiPreview1, Instance, MemoryInstance) -> Unit,
    ) {
        val store = Store(StoreConfig(canonicalizeNaNs = true))
        val host = WasiPreview1(WasiConfig(limits = limits, sockets = grants.toList()))
        try {
            val guest = host.instantiate(store, module)
            test(host, guest, guest.memories.single())
        } finally {
            host.close()
            store.cancel()
        }
    }

    @Test
    fun guestCanAcceptAndEchoOneMessageAcrossDisjointBuffers(): Unit = runBlocking {
        var shutdown = false
        val stream = object : Socket() {
            override suspend fun receive(maximum: Int, peek: Boolean, waitAll: Boolean, nonblocking: Boolean): WasiReceived {
                assertTrue(peek && waitAll && nonblocking)
                assertEquals(5, maximum)
                return WasiReceived("hello".encodeToByteArray())
            }

            override suspend fun send(bytes: ByteArray, nonblocking: Boolean): Int {
                assertTrue(nonblocking)
                assertEquals("hello", bytes.decodeToString())
                return 3
            }

            override suspend fun shutdown(read: Boolean, write: Boolean) { shutdown = read && write }
        }
        val listener = object : Socket(WasiSocketKind.Listener) {
            override suspend fun accept(nonblocking: Boolean): WasiSocket {
                assertFalse(nonblocking)
                return stream
            }
        }
        process(WasiSocketGrant(listener)) { host, guest, mem ->
            mem.iovec(0, 100, 2)
            mem.iovec(8, 200, 3)
            assertEquals(listOf(i32(3)), guest.invoke("echo"))
            assertTrue(shutdown)
            assertEquals(4u, mem.u32(16))
            assertEquals(5u, mem.u32(20))
            assertEquals(0, mem.u16(24))
            assertEquals("llo", mem.load(200, 3).decodeToString())
            assertFailsWith<SnapshotStateException> { KwasmSnapshot.capture(guest) }
            assertEquals(0, call(host, "fd_close", i32(4)))
            assertEquals(1, stream.closes)
        }
        assertEquals(1, stream.closes)
        assertEquals(1, listener.closes)
    }

    @Test
    fun quotaRightsAndMemoryChecksPrecedeNetworkEffects(): Unit = runBlocking {
        val listener = object : Socket(WasiSocketKind.Listener) {
            override suspend fun accept(nonblocking: Boolean): WasiSocket = error("unexpected accept")
        }
        process(WasiSocketGrant(listener), limits = WasiLimits(maxDescriptors = 4)) { host, _, _ ->
            suspend fun accept(flags: Int, out: Int) = call(host, "sock_accept", i32(3), i32(flags), i32(out))
            assertEquals(WasiErrno.FAULT.code, accept(0, 65535))
            assertEquals(WasiErrno.INVAL.code, accept(1, 0))
            assertEquals(WasiErrno.MFILE.code, accept(0, 0))
        }
        val denied = Socket()
        process(WasiSocketGrant(denied, rightsBase = WasiRights.FD_READ)) { host, _, mem ->
            mem.iovec(0, 64, 1)
            assertEquals(WasiErrno.NOTCAPABLE.code, call(host, "sock_shutdown", i32(3), i32(1)))
            assertEquals(WasiErrno.NOTCAPABLE.code, call(host, "sock_send", i32(3), i32(0), i32(1), i32(0), i32(4)))
            assertEquals(WasiErrno.NOTSOCK.code, call(host, "sock_accept", i32(1), i32(0), i32(4)))
            assertEquals(WasiErrno.BADF.code, call(host, "sock_send", i32(99), i32(0), i32(1), i32(0), i32(4)))
        }
    }

    @Test
    fun datagramsKeepMessageBoundariesAndTheOriginalVectorTable(): Unit = runBlocking {
        var reads = 0
        val datagram = object : Socket(WasiSocketKind.Datagram) {
            override suspend fun receive(maximum: Int, peek: Boolean, waitAll: Boolean, nonblocking: Boolean): WasiReceived {
                assertEquals(4, maximum)
                reads++
                return WasiReceived(byteArrayOf(1, 2, 3, 4), true)
            }
        }
        process(WasiSocketGrant(datagram)) { host, _, mem ->
            suspend fun receive(flags: Int, out: Int) =
                call(host, "sock_recv", i32(3), i32(0), i32(2), i32(flags), i32(16), i32(out))
            mem.iovec(0, 8, 2)
            mem.iovec(8, 65535, 2)
            assertEquals(WasiErrno.FAULT.code, receive(0, 22))
            mem.iovec(8, 64, 2)
            assertEquals(WasiErrno.INVAL.code, receive(4, 22))
            assertEquals(WasiErrno.FAULT.code, receive(0, 65535))
            assertEquals(0, reads)
            assertEquals(0, receive(0, 22))
            assertEquals(1, mem.u16(22))
            assertEquals(4u, mem.u32(16))
            assertContentEquals(byteArrayOf(3, 4), mem.load(64, 2))
            mem.iovec(8, 64, 2)
            assertEquals(0, call(host, "fd_read", i32(3), i32(0), i32(2), i32(16)))
            assertEquals(2, reads)
        }
    }

    @Test
    fun pollOmitsBlockedDescriptorsAndWaitCanBeCancelled(): Unit = runBlocking {
        withTimeout(5_000) {
            var polling = CompletableDeferred<Unit>()
            var ready = true
            val socket = object : Socket() {
                override fun ready(write: Boolean): WasiSocketReady? {
                    if (ready) return WasiSocketReady(12uL, hangup = true)
                    polling.complete(Unit)
                    return null
                }
            }
            process(WasiSocketGrant(socket)) { host, guest, mem ->
                mem.storeByte(72, 1)
                mem.storeI32(80, 3)
                assertEquals(listOf(i32(0)), guest.invoke("wait"))
                assertEquals(12u, mem.u32(144))
                assertEquals(1, mem.u16(152))
                ready = false
                mem.storeI64(112, 99)
                mem.storeByte(120, 0)
                mem.storeI32(128, 1)
                mem.storeI64(136, 0)
                mem.storeI16(152, 0)
                assertEquals(0, call(host, "poll_oneoff", i32(64), i32(176), i32(2), i32(32)))
                assertEquals(1u, mem.u32(32))
                assertEquals(99u, mem.u32(176))
                polling = CompletableDeferred()
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { guest.invoke("wait") }
                polling.await()
                assertFalse(waiting.isCompleted)
                guest.store.cancel()
                assertFailsWith<CancellationException> { waiting.await() }
            }
            assertEquals(1, socket.closes)
        }
    }

    @Test
    fun raiseNeverSignalsTheEmbeddingProcess(): Unit = runBlocking {
        process { _, guest, _ ->
            suspend fun raise(id: Int) = guest.invoke("raise", listOf(i32(id)))
            for (id in listOf(0, -1, 31, 256)) assertEquals(listOf(i32(WasiErrno.INVAL.code)), raise(id))
            for (id in listOf(13, 16, 17, 22, 27)) assertEquals(listOf(i32(0)), raise(id))
            for (id in 18..21) assertEquals(listOf(i32(WasiErrno.NOTSUP.code)), raise(id))
            assertEquals(143u, assertFailsWith<WasiProcessExit> { raise(15) }.exitCode)
        }
    }
}
