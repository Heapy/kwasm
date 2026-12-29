package io.heapy.kwasm.wasi

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.binary.ValType.I32

private const val PEEK = 1
private const val WAIT_ALL = 2
private const val READ = 1
private const val WRITE = 2
private val COMMON = WasiRights.FD_FDSTAT_SET_FLAGS or WasiRights.FD_FILESTAT_GET or WasiRights.POLL_FD_READWRITE
private val CONNECTED = COMMON or WasiRights.FD_READ or WasiRights.FD_WRITE or WasiRights.SOCK_SHUTDOWN
private val LISTENER = COMMON or WasiRights.SOCK_ACCEPT

@ExperimentalKwasmApi
public enum class WasiSocketKind { Listener, Stream, Datagram }

/** A listener grants only [rightsInheriting] to newly accepted streams. */
@ExperimentalKwasmApi
public class WasiSocketGrant(
    public val socket: WasiSocket,
    public val nonblocking: Boolean = false,
    public val rightsBase: ULong = if (socket.kind == WasiSocketKind.Listener) LISTENER else CONNECTED,
    public val rightsInheriting: ULong = if (socket.kind == WasiSocketKind.Listener) CONNECTED else 0uL,
) {
    init {
        val listener = socket.kind == WasiSocketKind.Listener
        require((if (listener) LISTENER else CONNECTED).includesRights(rightsBase))
        require((if (listener) CONNECTED else 0uL).includesRights(rightsInheriting))
    }
}

@ExperimentalKwasmApi
public class WasiSocketException(public val errno: WasiErrno, cause: Throwable? = null) :
    Exception("WASI socket operation failed with $errno", cause) {
    init { require(errno != WasiErrno.SUCCESS) }
}

@ExperimentalKwasmApi
public class WasiReceived(public val bytes: ByteArray, public val truncated: Boolean = false)

@ExperimentalKwasmApi
public class WasiSocketReady(public val bytes: ULong = 0uL, public val hangup: Boolean = false)

/**
 * Explicitly supplied, already bound listener or connected endpoint. A message spans all iovecs.
 * Implementations must support cancellation, report errors via [WasiSocketException], and return
 * AGAIN on a nonblocking operation that would wait. A readiness probe must never consume data.
 */
@ExperimentalKwasmApi
public interface WasiSocket {
    public val kind: WasiSocketKind

    public suspend fun accept(nonblocking: Boolean): WasiSocket = throw WasiSocketException(WasiErrno.NOTSUP)
    public suspend fun receive(maximum: Int, peek: Boolean, waitAll: Boolean, nonblocking: Boolean): WasiReceived =
        throw WasiSocketException(WasiErrno.NOTSUP)
    public suspend fun send(bytes: ByteArray, nonblocking: Boolean): Int = throw WasiSocketException(WasiErrno.NOTSUP)
    public suspend fun shutdown(read: Boolean, write: Boolean): Unit = throw WasiSocketException(WasiErrno.NOTSUP)
    /** Return null while the requested direction would block. */
    public fun ready(write: Boolean): WasiSocketReady?
    public suspend fun close()
}

internal class SocketDescriptor(grant: WasiSocketGrant) : Descriptor(
    if (grant.socket.kind == WasiSocketKind.Datagram) WasiFileType.SOCKET_DGRAM else WasiFileType.SOCKET_STREAM,
    grant.rightsBase,
    grant.rightsInheriting,
    if (grant.nonblocking) WasiFdFlags.NONBLOCK else 0,
) {
    val socket = grant.socket
    val nonblocking get() = flags and WasiFdFlags.NONBLOCK != 0
    override val snapshotKind: WasiSnapshotDescriptorKind
        get() = throw SnapshotStateException("live sockets are not portable")
    override suspend fun close() = socket.close()

    suspend fun transfer(
        memory: GuestMemory,
        vectors: LongArray,
        write: Boolean,
        result: Long,
        receiveFlags: Int = 0,
        flagsOut: Long? = null,
    ): WasiErrno {
        memory.check(result, 4)
        flagsOut?.let { memory.check(it, 2) }
        // The vector table and all input/output ranges have been validated before any socket effect.
        val total = vectors.sumOf { GuestIovec(it).length }
        if (write) {
            val data = ByteArray(total)
            var cursor = 0
            for (bits in vectors) {
                val vector = GuestIovec(bits)
                memory.gather(vector, data, cursor)
                cursor += vector.length
            }
            val sent = socket.send(data, nonblocking)
            if (sent !in 0..total || socket.kind == WasiSocketKind.Datagram && sent != total) fail(WasiErrno.IO)
            memory.writeU32(result, sent.toUInt())
        } else {
            val message = socket.receive(
                total, receiveFlags and PEEK != 0, receiveFlags and WAIT_ALL != 0, nonblocking,
            )
            if (message.bytes.size > total || message.truncated && socket.kind != WasiSocketKind.Datagram) fail(WasiErrno.IO)
            var cursor = 0
            for (bits in vectors) {
                val vector = GuestIovec(bits)
                val count = minOf(vector.length, message.bytes.size - cursor)
                if (count > 0) memory.scatter(vector, message.bytes, cursor, count)
                cursor += count
                if (cursor == message.bytes.size) break
            }
            memory.writeU32(result, cursor.toUInt())
            flagsOut?.let { memory.writeU16(it, if (message.truncated) 1 else 0) }
        }
        return WasiErrno.SUCCESS
    }
}

private fun WasiDescriptorTable.socket(fd: Int, right: ULong): SocketDescriptor {
    val descriptor = this[fd] as? SocketDescriptor ?: fail(WasiErrno.NOTSOCK)
    descriptor.requireRight(right)
    return descriptor
}

internal fun WasiOperations.registerSockets() {
    errno("sock_accept", I32, I32, I32) { memory, args ->
        val listener = descriptors.socket(i32(args, 0), WasiRights.SOCK_ACCEPT)
        val flags = i32(args, 1)
        if (flags and WasiFdFlags.NONBLOCK.inv() != 0) fail(WasiErrno.INVAL)
        val result = ptr(args, 2)
        memory.check(result, 4)
        val fd = descriptors.open {
            val stream = listener.socket.accept(listener.nonblocking)
            if (stream.kind != WasiSocketKind.Stream) {
                stream.close()
                fail(WasiErrno.IO)
            }
            SocketDescriptor(WasiSocketGrant(stream, flags != 0, listener.rightsInheriting))
        }
        memory.writeU32(result, fd.toUInt())
        WasiErrno.SUCCESS
    }
    errno("sock_recv", I32, I32, I32, I32, I32, I32) { memory, args ->
        val d = descriptors.socket(i32(args, 0), WasiRights.FD_READ)
        val flags = i32(args, 3)
        if (flags and (PEEK or WAIT_ALL).inv() != 0) fail(WasiErrno.INVAL)
        d.transfer(memory, vectorIo.vectors(memory, args), false, ptr(args, 4), flags, ptr(args, 5))
    }
    errno("sock_send", I32, I32, I32, I32, I32) { memory, args ->
        val d = descriptors.socket(i32(args, 0), WasiRights.FD_WRITE)
        if (i32(args, 3) != 0) fail(WasiErrno.INVAL)
        d.transfer(memory, vectorIo.vectors(memory, args), true, ptr(args, 4))
    }
    errno("sock_shutdown", I32, I32) { _, args ->
        val socket = descriptors.socket(i32(args, 0), WasiRights.SOCK_SHUTDOWN).socket
        val flags = i32(args, 1)
        if (flags !in 1..3) fail(WasiErrno.INVAL)
        socket.shutdown(flags and READ != 0, flags and WRITE != 0)
        WasiErrno.SUCCESS
    }
}
