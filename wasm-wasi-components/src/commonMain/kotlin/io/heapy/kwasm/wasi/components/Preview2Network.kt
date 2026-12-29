package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.WasiInput
import io.heapy.kwasm.wasi.WasiOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Preview 2 errors are enum values. Preview 3 uses a variant and a different set of cases. */
internal inline fun socketOp(block: () -> Any?): ComponentVariant = try {
    ok(block())
} catch (e: NetworkError) {
    err(when (e.code) {
        "connection-broken" -> "connection-reset"
        "other" -> "unknown"
        else -> e.code
    })
}

internal class Network(val owner: Sockets) : ComponentResource

internal fun Sockets.requireNetwork(value: ComponentResource): WasiNetwork {
    if ((value as? Network)?.owner !== this) netFail("invalid-argument")
    return policy
}

internal abstract class SubscriptionOwner : ComponentResource {
    private var subscriptions = 0

    fun subscribe(): Pollable {
        subscriptions++
        return object : Polled {
            private var released = false
            override suspend fun ready(): Boolean = try {
                available()
            } catch (_: NetworkError) {
                true
            }

            override suspend fun drop() {
                if (!released) {
                    subscriptions--
                    released = true
                }
            }
        }
    }

    protected abstract fun available(): Boolean

    protected open suspend fun release() {}

    final override suspend fun drop() {
        try {
            if (subscriptions != 0) throw ComponentTrap("drop network pollables first")
        } finally {
            release()
        }
    }
}

internal class Addresses(private val result: Deferred<Result<List<ComponentVariant>>>) : SubscriptionOwner() {
    private var index = 0
    override fun available() = result.isCompleted
    override suspend fun release() = result.cancelAndJoin()

    suspend fun next(): ComponentVariant {
        if (!available()) netFail("would-block")
        val item = result.await().getOrThrow().getOrNull(index)
        if (item != null) index++
        return option(item)
    }
}

internal suspend fun lookup(network: WasiNetwork, name: String): Addresses {
    val resolve = network.resolver(name)
    return Addresses(componentAsync {
        try {
            Result.success(resolve())
        } catch (e: CancellationException) {
            throw e
        } catch (e: NetworkError) {
            Result.failure(e)
        } catch (_: Exception) {
            Result.failure(NetworkError("permanent-resolver-failure"))
        }
    })
}

/** Bind and listen complete locally, but remain in progress until the guest calls finish. */
internal class Preview2Socket(
    private val host: Host,
    val socket: Sockets.Socket,
) : SubscriptionOwner() {
    private enum class Operation { Bind, Listen, Connect }
    private var pending: Operation? = null
    private var started: TimeMark? = null
    private var input: Input? = null
    private var output: Output? = null
    private var readShut = false
    private var writeShut = false
    private var datagrams = 0

    private val expired get() = started?.elapsedNow()?.inWholeMilliseconds?.let {
        it >= host.sockets.policy.timeoutMillis
    } == true

    override fun available() = when (pending) {
        Operation.Bind, Operation.Listen -> true
        Operation.Connect -> expired || socket.ready(write = true)
        null -> !socket.listening || socket.ready()
    }

    override suspend fun release() {
        try {
            if (input != null || output != null || datagrams != 0) throw ComponentTrap("drop socket streams first")
        } finally {
            try {
                input?.stop()
                output?.stop()
            } finally {
                socket.drop()
            }
        }
    }

    private fun start() {
        if (pending != null) netFail("concurrency-conflict")
    }

    private fun finish(operation: Operation) {
        if (pending != operation) netFail("not-in-progress")
        pending = null
    }

    fun bind(network: ComponentResource, address: ComponentVariant) {
        start()
        host.sockets.requireNetwork(network)
        socket.bind(WasiAddress.from(address))
        pending = Operation.Bind
    }

    fun finishBind() = finish(Operation.Bind)

    val local: ComponentVariant get() {
        if (pending == Operation.Bind) netFail("invalid-state")
        return socket.local.variant()
    }

    val peer: ComponentVariant get() {
        if (pending == Operation.Connect) netFail("invalid-state")
        return socket.peer.variant()
    }

    val listening get() = pending == null && socket.listening

    fun listen() {
        start()
        socket.startListening()
        pending = Operation.Listen
    }

    fun finishListen() = finish(Operation.Listen)

    fun connect(network: ComponentResource, address: ComponentVariant) {
        start()
        host.sockets.requireNetwork(network)
        socket.startConnect(WasiAddress.from(address))
        started = TimeSource.Monotonic.markNow()
        pending = Operation.Connect
    }

    suspend fun finishConnect(): List<ComponentResource> {
        finish(Operation.Connect)
        if (!socket.finishConnect()) {
            if (expired) {
                socket.drop()
                netFail("timeout")
            }
            pending = Operation.Connect
            netFail("would-block")
        }
        return streams()
    }

    fun accept(): List<ComponentResource> {
        if (!listening) netFail("invalid-state")
        val peer = Preview2Socket(host, socket.accept() ?: netFail("would-block"))
        return listOf(peer) + peer.streams()
    }

    private fun streams(): List<ComponentResource> {
        val reader = Input(WasiInput(socket::read), host.transferLimit) { input = null }
        val writer = Output(WasiOutput(socket::write), host.transferLimit) { output = null }
        input = reader
        output = writer
        return listOf(reader, writer)
    }

    suspend fun shutdown(direction: String) {
        if (pending != null || !socket.connected) netFail("invalid-state")
        if (direction != "send" && !readShut) {
            input?.stop()
            socket.shutdown(write = false)
            readShut = true
        }
        if (direction != "receive" && !writeShut) {
            output?.let {
                it.flush(blocking = true)
                it.closed = true
            }
            socket.shutdown(write = true)
            writeShut = true
        }
    }

    fun stream(remote: ComponentVariant): List<ComponentResource> {
        if (pending != null || !socket.bound) netFail("invalid-state")
        if (datagrams > 0) throw ComponentTrap("drop previous UDP streams before reconnecting")
        socket.associate((remote.value as? ComponentVariant)?.let(WasiAddress::from))
        datagrams = 2
        return listOf(IncomingDatagrams(socket, host.transferLimit) { datagrams-- }, OutgoingDatagrams(socket) { datagrams-- })
    }
}

internal class IncomingDatagrams(
    private val socket: Sockets.Socket,
    private val limit: Int,
    private val done: () -> Unit,
) : SubscriptionOwner() {
    private var cached: Result<Pair<ByteArray, WasiAddress>>? = null

    override suspend fun release() = done()

    override fun available(): Boolean {
        if (cached == null && socket.ready()) {
            cached = try {
                socket.tryReceive()?.let { Result.success(it) }
            } catch (e: NetworkError) {
                Result.failure(e)
            }
        }
        return cached != null
    }

    fun receive(maximum: Long): List<ComponentRecord> {
        val batch = mutableListOf<ComponentRecord>()
        var remaining = limit
        while (batch.size.toULong() < maximum.toULong() && batch.size < MAX_BATCH && available()) {
            val packet = checkNotNull(cached)
            if (batch.isNotEmpty() && (packet.isFailure || packet.getOrThrow().first.size > remaining)) break
            cached = null
            val (data, address) = packet.getOrThrow()
            batch.add(ComponentRecord("data" to data, "remote-address" to address.variant()))
            remaining -= data.size
        }
        return batch
    }
}

internal class OutgoingDatagrams(private val socket: Sockets.Socket, private val done: () -> Unit) : SubscriptionOwner() {
    private var permit = -1
    override suspend fun release() = done()
    override fun available(): Boolean = socket.ready(write = true)

    fun checkSend(): Long {
        permit = -1
        permit = if (available()) MAX_BATCH else 0
        return permit.toLong()
    }

    fun send(items: List<ComponentRecord>): Long {
        if (items.size > permit) throw ComponentTrap("datagram send exceeds check-send")
        permit = -1
        var sent = 0L
        try {
            for (item in items) {
                val remote = (item["remote-address"] as ComponentVariant).value as? ComponentVariant
                if (!socket.trySend(item["data"] as ByteArray, remote?.let(WasiAddress::from))) break
                sent++
            }
        } catch (e: NetworkError) {
            if (sent == 0L) throw e
        }
        return sent
    }
}

private const val MAX_BATCH = 32
