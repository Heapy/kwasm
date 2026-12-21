package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.WasiInput
import io.heapy.kwasm.wasi.WasiOutput
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal fun networkFailure(error: Exception): ComponentVariant =
    err(if (error is NetworkError) ComponentVariant(error.code) else ComponentVariant("other", option(null)))

internal inline fun networkOp(block: () -> Any?): ComponentVariant = try {
    ok(block())
} catch (error: NetworkError) {
    networkFailure(error)
}

internal class Sockets(private val host: Host) {
    val policy get() = host.services.network ?: netFail("access-denied")
    var count = 0
        private set

    fun create(tcp: Boolean, ipv6: Boolean): Socket {
        if (count >= policy.maxSockets) netFail("out-of-memory")
        return Socket(tcp, ipv6, openSocket(tcp, ipv6))
    }

    private enum class State { Unbound, Bound, Listening, Connecting, Connected, Closed }

    inner class Socket(
        private val tcp: Boolean,
        private val ipv6: Boolean,
        private val io: SocketIO,
        private val options: LongArray = LongArray(SocketOption.entries.size) { SocketOption.entries[it].initial },
    ) : ComponentResource {
        private var references = 1
        private var dropped = false
        private var state = State.Unbound
        private var remote: WasiAddress? = null
        private var sending = false
        private var receiving = false
        val listening get() = state == State.Listening
        val family get() = if (ipv6) "ipv6" else "ipv4"
        val local get() = if (state == State.Unbound || state == State.Closed) invalid() else io.local
        val peer get() = remote ?: invalid()

        init { count++ }

        private fun invalid(): Nothing = netFail("invalid-state")

        private fun release() {
            if (--references == 0) close()
        }

        private fun close() {
            if (state != State.Closed) {
                state = State.Closed
                count--
                remote = null
                io.close()
            }
        }

        override suspend fun drop() {
            if (!dropped) {
                dropped = true
                release()
            }
        }

        private suspend fun <T : Any> waitFor(poll: () -> T?): T {
            fun attempt(): T? {
                if (state == State.Closed) invalid()
                return poll()
            }
            return attempt() ?: withTimeoutOrNull(policy.timeoutMillis) {
                var value: T?
                do {
                    delay(1)
                    value = attempt()
                } while (value == null)
                value
            } ?: netFail("timeout")
        }

        private fun validate(address: WasiAddress, local: Boolean = false) {
            if (address.ipv6 != ipv6 || !address.unicast ||
                !local && (address.port == 0 || address.unspecified)) netFail("invalid-argument")
        }

        fun bind(requested: WasiAddress) {
            if (state != State.Unbound) invalid()
            validate(requested, local = true)
            val actual = if (requested.unspecified && policy.localOnly) {
                WasiAddress.localhost(requested.port, ipv6)
            } else requested
            policy.check(if (tcp) SocketUse.TcpBind else SocketUse.UdpBind, actual)
            io.bind(actual)
            state = State.Bound
        }

        private fun implicitBind() {
            if (state == State.Unbound) bind(WasiAddress(List(if (ipv6) 8 else 4) { 0 }))
        }

        suspend fun connect(address: WasiAddress) {
            if (!tcp) {
                validate(address)
                policy.check(SocketUse.UdpSend, address)
                implicitBind()
                remote = address
                state = State.Connected
                return
            }
            if (state != State.Unbound && state != State.Bound) invalid()
            try {
                validate(address)
                policy.check(SocketUse.TcpConnect, address)
                if (policy.localOnly) implicitBind()
                state = State.Connecting
                if (!io.connect(address)) waitFor { if (io.finishConnect()) Unit else null }
                remote = address
                state = State.Connected
            } finally {
                if (state != State.Connected) close()
            }
        }

        fun disconnect() {
            if (state != State.Connected) invalid()
            remote = null
            state = State.Bound
        }

        fun listen(): ComponentStream {
            if (state != State.Bound && state != State.Unbound) invalid()
            implicitBind()
            io.listen(get(SocketOption.Backlog).toInt())
            state = State.Listening
            references++
            return object : ComponentStream {
                private var ended = false

                override suspend fun read(maxElements: Int): List<Socket>? {
                    if (ended) return null
                    if (maxElements == 0) return emptyList()
                    return try {
                        listOf(waitFor { accept() })
                    } catch (_: NetworkError) {
                        drop()
                        null
                    }
                }

                override suspend fun drop() {
                    if (!ended) {
                        ended = true
                        release()
                    }
                }
            }
        }

        private fun accept(): Socket? {
            val (socket, address) = io.accept() ?: return null
            try {
                if (address.ipv6 != ipv6 || address.mapped) netFail("access-denied")
                policy.check(SocketUse.TcpAccept, address)
                if (count >= policy.maxSockets) netFail("out-of-memory")
                for (key in SocketOption.entries) {
                    if (key != SocketOption.Backlog && key.initial != get(key)) socket.option(key, get(key))
                }
                return Socket(true, ipv6, socket, options.copyOf()).also {
                    it.state = State.Connected
                    it.remote = address
                }
            } catch (e: NetworkError) {
                socket.close()
                if (e.code == "access-denied") return null
                throw e
            }
        }

        private fun retain(future: ComponentFuture): ComponentFuture {
            references++
            return object : ComponentFuture by future {
                private var ended = false
                override suspend fun drop() {
                    if (ended) return
                    ended = true
                    try { future.drop() } finally { release() }
                }
            }
        }

        suspend fun send(source: ComponentStream): ComponentFuture {
            if (state != State.Connected || sending) {
                source.drop()
                return componentFuture { err(ComponentVariant("invalid-state")) }
            }
            sending = true
            references++
            val future = host.writeBytes(source, WasiOutput { waitFor { io.write(it) } }, ::networkFailure) {
                try { io.shutdown(write = true) } finally { release() }
            }
            return retain(future)
        }

        fun receive(): List<Any?> {
            if (state != State.Connected || receiving) {
                return listOf(object : ComponentStream {
                    override suspend fun read(maxElements: Int): List<Any?>? = null
                }, object : ComponentFuture {
                    override suspend fun await(): Any? = err(ComponentVariant("invalid-state"))
                })
            }
            receiving = true
            references++
            val (stream, future) = host.readBytes(
                WasiInput { limit -> waitFor { io.read(minOf(limit, 65536)) } }, ::networkFailure,
            ) { io.shutdown(write = false) }
            val reader = object : ComponentStream by (stream as ComponentStream) {
                private var ended = false
                override suspend fun drop() {
                    if (ended) return
                    ended = true
                    try { (stream as ComponentStream).drop() } finally { release() }
                }
            }
            return listOf(reader, retain(future as ComponentFuture))
        }

        suspend fun sendTo(data: ByteArray, target: WasiAddress?) {
            val address = target ?: remote ?: netFail("invalid-argument")
            if (remote != null && address != remote) netFail("invalid-argument")
            validate(address)
            if (data.size > minOf(host.transferLimit, if (ipv6) 65527 else 65507)) netFail("datagram-too-large")
            policy.check(SocketUse.UdpSend, address)
            implicitBind()
            waitFor { if (io.send(data, address)) Unit else null }
        }

        suspend fun packet(): List<Any> {
            if (state == State.Unbound) invalid()
            return waitFor {
                val (data, address) = io.receive() ?: return@waitFor null
                if (address.ipv6 != ipv6 || address.mapped || remote != null && address != remote) return@waitFor null
                policy.check(SocketUse.UdpReceive, address)
                if (data.size > host.transferLimit) netFail("datagram-too-large")
                listOf(data, address.variant())
            }
        }

        fun get(key: SocketOption): Long {
            if (state == State.Closed) invalid()
            return options[key.ordinal]
        }

        fun set(key: SocketOption, value: Long) {
            if (state == State.Closed) invalid()
            if (value == 0L && key != SocketOption.KeepAlive) netFail("invalid-argument")
            val resolved = when (key) {
                SocketOption.Backlog -> {
                    if (state == State.Connecting || state == State.Connected) invalid()
                    value.toULong().coerceAtMost(4096u).toLong()
                }
                SocketOption.Receive, SocketOption.Send -> value.toULong().coerceAtMost(4_194_304u).toLong()
                SocketOption.Count -> value.toULong().coerceAtMost(127u).toLong()
                SocketOption.Interval, SocketOption.Idle -> value.toULong().coerceIn(1_000_000_000u, 32_767_000_000_000u).toLong()
                else -> value
            }
            if (key != SocketOption.Backlog || listening) io.option(key, resolved)
            options[key.ordinal] = resolved
        }
    }
}
