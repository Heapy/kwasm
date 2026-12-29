package io.heapy.kwasm.component

import io.heapy.kwasm.Value
import kotlinx.coroutines.*
import kotlin.test.*

class ChannelTest {
    private fun channels(block: suspend ComponentInstance.() -> Unit) = runBlocking {
        withTimeout(5_000) {
            val instance = ComponentLinker().instantiate(Component.decode(fixture("channels")))
            try {
                instance.block()
                assertEquals(0, instance.runtime.scheduler.jobs)
                assertTrue(instance.runtime.owners.isEmpty())
            } finally {
                instance.close()
                instance.store.cancel()
            }
        }
    }

    @Test
    fun syncCopiesCanParkOnHostDataAboveFourGiB() = channels {
        var drops = 0
        val stream = object : ComponentStream {
            override suspend fun read(maxElements: Int): List<Any?> {
                assertEquals(4, maxElements)
                yield()
                return listOf(128, 255)
            }
            override suspend fun drop() { drops++ }
        }
        val value = object : ComponentFuture {
            override suspend fun await(): Int { yield(); return 255 }
            override suspend fun drop() { drops++ }
        }
        assertEquals((32L shl 32) or 0xff80L, call("read", arguments = listOf(stream)))
        assertEquals(255, call("get", arguments = listOf(value)))
        assertEquals(2, drops)
    }

    @Test
    fun partialWriteAndClosePreserveProgressAndACompletedFuture() = channels {
        assertEquals(0x5678, call("pair"))
        assertEquals(42, call("send"))
    }

    @Test
    fun asynchronousCancelKeepsBuffersUntilHostCleanup() = channels {
        var drops = 0
        var exits = 0
        suspend fun blocked(): Nothing = try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                delay(5)
                exits++
            }
        }
        val stream = object : ComponentStream {
            override suspend fun read(maxElements: Int): List<Any?>? = blocked()
            override suspend fun drop() { assertEquals(1, exits); drops++ }
        }
        val value = object : ComponentFuture {
            override suspend fun await(): Any? = blocked()
            override suspend fun drop() { assertEquals(2, exits); drops++ }
        }
        assertEquals(2, call("cancel", arguments = listOf(stream)))
        assertEquals(2, call("cancel-future", arguments = listOf(value)))
        assertEquals(2, drops)
    }

    private val byte = Wire(Kind.U8)
    private val stream = Wire(Kind.STREAM, listOf(byte))
    private val future = Wire(Kind.FUTURE, listOf(byte))

    private fun exercise(block: suspend Activation.(Options) -> Unit) = runBlocking {
        withTimeout(5_000) {
            val component = Component.decode(fixture("strings"), ComponentLimits(maxChunkElements = 4))
            val memory = (component.plan.steps.first { it.second is Lift }.second as Lift).options
            val options = Options().apply {
                this.memory = memory.memory
                this.realloc = memory.realloc
                async = true
            }
            val i = ComponentLinker().instantiate(component)
            try {
                i.runtime.execute { i.runtime.activations.single().block(options) }
            } finally {
                i.close()
                i.store.cancel()
            }
        }
    }

    private suspend fun Activation.op(t: Wire, action: Int, options: Options, vararg args: Int): Long {
        val op = Builtin((if (t.kind == Kind.STREAM) 0x0e else 0x15) + action, options, data = t)
        val results = channel(op, args.map { Value.I32(it) })
        return when (val v = results.singleOrNull()) {
            is Value.I64 -> v.v
            is Value.I32 -> v.v.toLong()
            else -> 0
        }
    }

    @Test
    fun byteChunksKeepUnsignedValuesAndDoNotAliasGuestStorage() = exercise { opts ->
        val memory = CanonicalMemory(this, opts).memory
        val data = byteArrayOf(0, 127, -128, -1, 4)
        memory.store(65531, data)
        fun buffer(pos: Long, length: Int) = GuestBuffer(CanonicalABI(CallScope(this), opts), byte, pos, length)
        val read = buffer(65531, 5)
        assertFailsWith<ComponentTrap> { read.read(5) }
        val first = read.read(4)
        assertEquals(listOf<Any?>(0, 127, 128, 255), first)
        assertEquals(listOf<Any?>(4), read.read(1))
        memory.fill(65531, 5, 0)
        val write = buffer(65532, 4)
        write.write(first)
        assertEquals(4, write.progress)
        assertContentEquals(data.copyOf(4), memory.load(65532, 4))
        buffer(0, 2).write(listOf(128, 235))
        assertContentEquals(byteArrayOf(-128, -21), memory.load(0, 2))
        assertFailsWith<ComponentTrap> { buffer(0, 1).write(listOf(256)) }
    }

    @Test
    fun writerProgressIsBoundedByReaderAndClosedReaderNotifiesWriter() = exercise { opts ->
        val pair = op(stream, 0, opts)
        val reader = pair.toInt()
        val writer = (pair ushr 32).toInt()
        val memory = CanonicalMemory(this, opts).memory
        memory.store(0, byteArrayOf(11, 12, 13, 14, 15, 16))
        assertEquals(-1L, op(stream, 2, opts, writer, 0, 6))
        assertEquals(2L shl 4, op(stream, 1, opts, reader, 100, 2))
        assertContentEquals(byteArrayOf(11, 12), memory.load(100, 2))
        val waitable = handles[writer] as Waitable
        val set = WaitSet()
        waitable.join(set)
        assertTrue(set.ready())
        assertEquals(2 shl 4, set.take().payload)
        assertFalse(set.ready())
        waitable.join(null)
        assertEquals(-1L, op(stream, 2, opts, writer, 2, 4))
        op(stream, 5, opts, reader)
        assertEquals(1, waitable.take().payload)
        assertFailsWith<ComponentTrap> { op(stream, 2, opts, writer, 2, 4) }
        op(stream, 6, opts, writer)
        assertTrue(runtime.owners.isEmpty())
    }

    @Test
    fun cancellationAndEmptyBuffersDoNotConsumeAValue() = exercise { opts ->
        val pair = op(stream, 0, opts)
        val r = pair.toInt()
        val w = (pair ushr 32).toInt()
        assertEquals(-1L, op(stream, 1, opts, r, 100, 10))
        assertEquals(2L, op(stream, 3, opts, r))
        assertFailsWith<ComponentTrap> { op(stream, 3, opts, r) }
        assertEquals(-1L, op(stream, 1, opts, r, 0, 0))
        assertEquals(0L, op(stream, 2, opts, w, 0, 0))
        assertEquals(2L, op(stream, 3, opts, r))
        op(stream, 6, opts, w)
        assertEquals(1L, op(stream, 1, opts, r, 0, 10))
        op(stream, 5, opts, r)
    }

    @Test
    fun futureReceivesExactlyOneValueAndCannotLoseItsWriter() = exercise { opts ->
        val pair = op(future, 0, opts)
        val r = pair.toInt()
        val w = (pair ushr 32).toInt()
        val m = CanonicalMemory(this, opts).memory
        m.storeByte(10, 87)
        assertFailsWith<ComponentTrap> { op(future, 6, opts, w) }
        assertEquals(-1L, op(future, 2, opts, w, 10))
        assertEquals(0L, op(future, 1, opts, r, 20))
        assertEquals(87, m.loadByte(20))
        assertEquals(0, (handles[w] as Waitable).take().payload)
        assertFailsWith<ComponentTrap> { op(future, 1, opts, r, 30) }
        op(future, 6, opts, w)
        op(future, 5, opts, r)
    }

    @Test
    fun readCancellationAndHostCompletionCannotDeliverTwice() = exercise { opts ->
        val input = CompletableDeferred<List<Any?>>()
        var drops = 0
        val reader = object : ComponentStream {
            override suspend fun read(maxElements: Int) = input.await()
            override suspend fun drop() { drops++ }
        }
        val call = CallScope(this)
        val index = call.lowerChannel(stream, reader)
        call.transfer()
        assertEquals(-1L, op(stream, 1, opts, index, 100, 8))
        val end = handles[index] as Waitable
        input.complete(listOf(1, 2))
        val status = op(stream, 3, opts, index)
        val event = if (status == -1L) {
            runtime.scheduler.drive { end.pending != null }
            end.take().payload
        } else status.toInt()
        assertTrue(event in setOf(2, 34, 32))
        assertNull(end.pending)
        op(stream, 5, opts, index)
        assertEquals(1, drops)
    }
}
