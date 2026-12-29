@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.wasi.net.*
import kotlinx.cinterop.*
import platform.posix.*

private fun flag(enabled: Boolean) = if (enabled) 1 else 0

private fun kw_address.wasi(): WasiAddress =
    WasiAddress.from(ByteArray(if (v6 != 0) 16 else 4) { ip[it] }, port, scope).copy(flow = flow)

private fun MemScope.addr(a: WasiAddress): CPointer<kw_address> = alloc<kw_address> {
    v6 = flag(a.ipv6)
    port = a.port
    scope = a.scope
    flow = a.flow
    a.bytes().forEachIndexed { index, value -> ip[index] = value }
}.ptr

internal actual fun numericAddress(text: String): WasiAddress? = memScoped {
    if (':' !in text && !text.all { it in '0'..'9' || it == '.' }) return null
    val address = alloc<kw_address>()
    if (kw_parse(text, address.ptr) != 1) netFail("invalid-argument")
    address.wasi()
}

private fun Int.checked(): Int {
    if (this >= 0) return this
    netFail(when (-this) {
        EADDRINUSE -> "address-in-use"
        EADDRNOTAVAIL -> "address-not-bindable"
        EACCES, EPERM -> "access-denied"
        EINVAL -> "invalid-argument"
        EAFNOSUPPORT, EPROTONOSUPPORT, ENOPROTOOPT -> "not-supported"
        ETIMEDOUT -> "timeout"
        ECONNREFUSED -> "connection-refused"
        ECONNRESET -> "connection-reset"
        ECONNABORTED -> "connection-aborted"
        EHOSTUNREACH, ENETUNREACH, ENETDOWN -> "remote-unreachable"
        ENOBUFS, ENOMEM, EMFILE, ENFILE -> "out-of-memory"
        EMSGSIZE -> "datagram-too-large"
        EPIPE, ENOTCONN -> "connection-broken"
        else -> "invalid-state"
    })
}

private fun Int.ready(): Int? =
    if (this == -EAGAIN || this == -EWOULDBLOCK || this == -EINTR || this == -EINPROGRESS) null else checked()

internal actual fun openSocket(tcp: Boolean, ipv6: Boolean): SocketIO =
    PosixSocket(kw_open(flag(tcp), flag(ipv6)).checked(), tcp, ipv6)

private class PosixSocket(private val fd: Int, private val tcp: Boolean, private val ipv6: Boolean) : SocketIO {
    private var buffer = ByteArray(0)
    override val local get() = memScoped {
        val address = alloc<kw_address>()
        kw_local(fd, address.ptr).checked()
        address.wasi()
    }

    override fun bind(address: WasiAddress) {
        memScoped { kw_bind(fd, flag(tcp), addr(address)).checked() }
    }

    override fun listen(backlog: Int) { kw_listen(fd, backlog).checked() }

    override fun accept(): Pair<SocketIO, WasiAddress>? = memScoped {
        val address = alloc<kw_address>()
        val next = kw_accept(fd, address.ptr)
        if (next == -ECONNABORTED) return null
        PosixSocket(next.ready() ?: return null, true, ipv6) to address.wasi()
    }

    override fun connect(address: WasiAddress): Boolean = memScoped { kw_connect(fd, addr(address)).ready() != null }
    override fun finishConnect(): Boolean = kw_connected(fd).ready() != null
    override fun ready(write: Boolean): Boolean = (kw_ready(fd, flag(write)).ready() ?: 0) > 0

    private fun read(maximum: Int, sender: CPointer<kw_address>?): ByteArray? {
        if (buffer.size < maximum) buffer = ByteArray(maximum)
        val n = buffer.usePinned { kw_recv(fd, it.addressOf(0), maximum, sender) }.ready() ?: return null
        return buffer.copyOf(n)
    }

    override fun read(maximum: Int): ByteArray? = read(maximum, null)
    override fun receive(): Pair<ByteArray, WasiAddress>? = memScoped {
        val source = alloc<kw_address>()
        val bytes = read(65536, source.ptr) ?: return null
        bytes to source.wasi()
    }

    private fun sendBytes(data: ByteArray, target: CPointer<kw_address>?): Int? =
        data.usePinned { kw_send(fd, if (data.isEmpty()) null else it.addressOf(0), data.size, target) }.ready()

    override fun write(data: ByteArray): Int? = sendBytes(data, null)
    override fun send(data: ByteArray, address: WasiAddress): Boolean =
        memScoped { sendBytes(data, addr(address)) == data.size }

    override fun option(key: SocketOption, value: Long) {
        val n = value.toInt()
        when (key) {
            SocketOption.Backlog -> kw_listen(fd, n)
            SocketOption.Receive -> kw_setopt(fd, SOL_SOCKET, SO_RCVBUF, n)
            SocketOption.Send -> kw_setopt(fd, SOL_SOCKET, SO_SNDBUF, n)
            SocketOption.KeepAlive -> kw_setopt(fd, SOL_SOCKET, SO_KEEPALIVE, n)
            SocketOption.Hop -> kw_hop(fd, flag(ipv6), n)
            SocketOption.Idle -> kw_idle(fd, (value / 1_000_000_000L).toInt())
            SocketOption.Count -> kw_keep_count(fd, n)
            SocketOption.Interval -> kw_keep_interval(fd, (value / 1_000_000_000L).toInt())
        }.checked()
    }

    override fun shutdown(write: Boolean) { kw_shutdown(fd, flag(write)) }
    override fun close() { platform.posix.close(fd) }
}
