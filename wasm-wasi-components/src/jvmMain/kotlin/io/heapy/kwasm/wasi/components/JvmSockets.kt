package io.heapy.kwasm.wasi.components

import java.io.IOException
import java.net.*
import java.nio.ByteBuffer
import java.nio.channels.*

internal actual fun asciiDomain(name: String): String? =
    try { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES).lowercase() } catch (_: IllegalArgumentException) { null }

internal actual fun numericAddress(text: String): WasiAddress? {
    if (':' in text) {
        if (text.any { it !in "0123456789abcdefABCDEF:." }) netFail("invalid-argument")
        return try {
            // A colon forces the JDK's literal parser. A host name never reaches this API.
            WasiAddress.from(InetAddress.getByName(text).address, 0)
        } catch (_: UnknownHostException) {
            netFail("invalid-argument")
        }
    }
    if (!text.all { it in '0'..'9' || it == '.' }) return null
    val parts = text.split('.')
    if (parts.size != 4) netFail("invalid-argument")
    return WasiAddress(parts.map {
        if (it.length > 1 && it.startsWith('0')) netFail("invalid-argument")
        it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: netFail("invalid-argument")
    })
}

private fun WasiAddress.nio() = InetSocketAddress(
    if (ipv6) Inet6Address.getByAddress(null, bytes(), scope) else InetAddress.getByAddress(bytes()), port,
)

private fun SocketAddress.wasi(): WasiAddress {
    this as InetSocketAddress
    return WasiAddress.from(address.address, port, (address as? Inet6Address)?.scopeId ?: 0)
}

private inline fun <T> nio(block: () -> T): T = try {
    block()
} catch (_: SecurityException) {
    netFail("access-denied")
} catch (_: UnsupportedOperationException) {
    netFail("not-supported")
} catch (_: IllegalArgumentException) {
    netFail("invalid-argument")
} catch (e: IOException) {
    netFail(when (e) {
        is BindException -> "address-in-use"
        is PortUnreachableException, is ConnectException -> "connection-refused"
        is NoRouteToHostException -> "remote-unreachable"
        is SocketTimeoutException -> "timeout"
        is ClosedChannelException -> "invalid-state"
        else -> "connection-reset"
    })
}

internal actual fun openSocket(tcp: Boolean, ipv6: Boolean): SocketIO = nio {
    JvmSocket(if (tcp) SocketChannel.open() else DatagramChannel.open(
        if (ipv6) StandardProtocolFamily.INET6 else StandardProtocolFamily.INET,
    ))
}

internal class JvmSocket(private var channel: NetworkChannel) : SocketIO {
    private val tcp get() = channel as SocketChannel
    private val udp get() = channel as DatagramChannel
    private var buffer: ByteBuffer? = null
    private var selector: Selector? = null

    init {
        try {
            (channel as SelectableChannel).configureBlocking(false)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override val local get() = nio { channel.localAddress.wasi() }

    override fun bind(address: WasiAddress) {
        nio {
            val endpoint = address.nio()
            try {
                channel.bind(endpoint)
            } catch (e: BindException) {
                if (channel !is SocketChannel) throw e
                channel.setOption(StandardSocketOptions.SO_REUSEADDR, true).bind(endpoint)
            }
        }
    }

    override fun listen(backlog: Int) {
        // Java NIO separates client and server channels. Transfer the reserved endpoint at listen.
        nio {
            val endpoint = channel.localAddress
            val server = ServerSocketChannel.open()
            try {
                server.configureBlocking(false)
                server.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                channel.close()
                server.bind(endpoint, backlog)
                channel = server
            } catch (e: Exception) {
                server.close()
                throw e
            }
        }
    }

    override fun accept(): Pair<SocketIO, WasiAddress>? = nio {
        val accepted = (channel as ServerSocketChannel).accept() ?: return@nio null
        try {
            JvmSocket(accepted) to accepted.remoteAddress.wasi()
        } catch (e: Exception) {
            accepted.close()
            throw e
        }
    }

    override fun connect(address: WasiAddress): Boolean = nio { tcp.connect(address.nio()) }
    override fun finishConnect(): Boolean = nio { tcp.finishConnect() }

    override fun ready(write: Boolean): Boolean = nio {
        val events = when (channel) {
            is ServerSocketChannel -> SelectionKey.OP_ACCEPT
            is SocketChannel -> SelectionKey.OP_CONNECT
            else -> if (write) SelectionKey.OP_WRITE else SelectionKey.OP_READ
        }
        val poll = selector ?: Selector.open().also { selector = it }
        val source = channel as SelectableChannel
        val key = source.keyFor(poll)?.interestOps(events) ?: source.register(poll, events)
        poll.selectedKeys().clear()
        poll.selectNow()
        key in poll.selectedKeys() && key.readyOps() and events != 0
    }

    private fun input(size: Int): ByteBuffer {
        val b = buffer?.takeIf { it.capacity() >= size } ?: ByteBuffer.allocate(size).also { buffer = it }
        b.clear()
        b.limit(size)
        return b
    }

    override fun read(maximum: Int): ByteArray? = nio {
        val b = input(maximum)
        when (val n = tcp.read(b)) {
            -1 -> ByteArray(0)
            0 -> null
            else -> b.array().copyOf(n)
        }
    }

    override fun write(data: ByteArray): Int? = nio { tcp.write(ByteBuffer.wrap(data)).takeIf { it > 0 } }

    override fun shutdown(write: Boolean) {
        try {
            if (write) tcp.shutdownOutput() else tcp.shutdownInput()
        } catch (_: IOException) {
            // The peer may have reset the connection.
        }
    }

    override fun send(data: ByteArray, address: WasiAddress): Boolean =
        nio { udp.send(ByteBuffer.wrap(data), address.nio()) == data.size }

    override fun receive(): Pair<ByteArray, WasiAddress>? = nio {
        val b = input(65536)
        val sender = udp.receive(b) ?: return@nio null
        b.array().copyOf(b.position()) to sender.wasi()
    }

    // Android and small JDK images may omit the extended options module.
    private fun tcpSetting(name: String, n: Int) {
        val supported = channel.supportedOptions().firstOrNull { it.name() == name && it.type() == Int::class.javaObjectType }
            ?: return
        @Suppress("UNCHECKED_CAST")
        channel.setOption(supported as java.net.SocketOption<Int>, n)
    }

    override fun option(key: SocketOption, value: Long) {
        nio {
            when (key) {
                SocketOption.KeepAlive -> if (channel is SocketChannel) {
                    channel.setOption(StandardSocketOptions.SO_KEEPALIVE, value != 0L)
                }
                SocketOption.Receive -> channel.setOption(StandardSocketOptions.SO_RCVBUF, value.toInt())
                SocketOption.Send -> if (channel !is ServerSocketChannel) {
                    channel.setOption(StandardSocketOptions.SO_SNDBUF, value.toInt())
                }
                SocketOption.Idle -> tcpSetting("TCP_KEEPIDLE", (value / 1_000_000_000L).toInt())
                SocketOption.Interval -> tcpSetting("TCP_KEEPINTERVAL", (value / 1_000_000_000L).toInt())
                SocketOption.Count -> tcpSetting("TCP_KEEPCOUNT", value.toInt())
                SocketOption.Backlog -> netFail("not-supported")
                SocketOption.Hop -> Unit // NIO has no unicast hop-limit option.
            }
        }
    }

    override fun close() {
        try { selector?.close() } catch (_: IOException) {}
        try { channel.close() } catch (_: IOException) {}
    }
}
