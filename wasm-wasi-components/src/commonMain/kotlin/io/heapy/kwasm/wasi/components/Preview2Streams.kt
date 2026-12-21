package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.CancellationException

internal class IoFailure(val cause: Throwable) : ComponentResource

internal open class IoStream(val limit: Int, private val release: suspend () -> Unit) : ComponentResource {
    var closed: Boolean = false
    private var children = 0

    fun subscribe(): Pollable {
        children++
        return object : Pollable {
            override fun delay(): ULong = 0uL
            override suspend fun block() {}
            override suspend fun drop() { children-- }
        }
    }

    override suspend fun drop() {
        try {
            if (children != 0) throw ComponentTrap("stream still has pollables")
        } finally {
            closed = true
            release()
        }
    }

    suspend inline fun io(block: () -> Any): ComponentVariant {
        if (closed) return err(ComponentVariant("closed"))
        return try {
            ok(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (trap: ComponentTrap) {
            throw trap
        } catch (failure: Exception) {
            closed = true
            err(ComponentVariant("last-operation-failed", IoFailure(failure)))
        }
    }
}

internal class Input(
    private val source: WasiInput,
    limit: Int,
    release: suspend () -> Unit = {},
) : IoStream(limit, release) {
    suspend fun read(n: Long, skip: Boolean = false): ComponentVariant {
        val maximum = minOf(n.toULong(), limit.toULong()).toInt()
        return io {
            val bytes = if (maximum == 0) byteArrayOf() else source.read(maximum)
            if (bytes.size > maximum) throw ComponentTrap("input exceeded read limit")
            if (bytes.isEmpty() && maximum > 0) {
                closed = true
                return err(ComponentVariant("closed"))
            }
            if (skip) bytes.size.toLong() else bytes
        }
    }
}

internal class Output(
    private val sink: WasiOutput,
    limit: Int,
    release: suspend () -> Unit = {},
) : IoStream(limit, release) {
    private var permit = 0

    suspend fun checkWrite() = io {
        permit = minOf(limit, 65536)
        permit.toLong()
    }

    suspend fun write(bytes: ByteArray, blocking: Boolean) = io {
        if (bytes.size > limit || (!blocking && bytes.size > permit)) throw ComponentTrap("write exceeds permit")
        permit = 0
        sink.writeAll(bytes)
    }

    suspend fun zeros(length: Long, blocking: Boolean): ComponentVariant {
        if (length !in 0..limit.toLong()) throw ComponentTrap("zero write exceeds transfer limit")
        return write(ByteArray(length.toInt()), blocking)
    }

    suspend fun splice(input: Input, length: Long): ComponentVariant {
        if (closed) return err(ComponentVariant("closed"))
        val result = input.read(minOf(length.toULong(), limit.toULong()).toLong())
        if (result.case != "ok") return result
        val bytes = result.value as ByteArray
        val written = write(bytes, blocking = true)
        return if (written.case == "ok") ok(bytes.size.toLong()) else written
    }
}

internal suspend fun WasiOutput.writeAll(bytes: ByteArray) {
    var offset = 0
    var step = bytes.size
    while (offset < bytes.size) {
        val count = minOf(step, bytes.size - offset)
        val n = write(if (offset == 0) bytes else bytes.copyOfRange(offset, offset + count))
        if (n !in 1..count) throw WasiFileSystemException(WasiErrno.IO)
        if (n < count) step = n
        offset += n
    }
}

internal fun Host.preview2Streams(b: WasiBindings) {
    P2IoError(b).errorToDebugString { (it as IoFailure).cause.toString() }
    P2IoStreams(b).apply {
        inputStreamSubscribe { (it as Input).subscribe() }
        inputStreamRead { input, n -> (input as Input).read(n) }
        inputStreamBlockingRead { input, n -> (input as Input).read(n) }
        inputStreamSkip { input, n -> (input as Input).read(n, skip = true) }
        inputStreamBlockingSkip { input, n -> (input as Input).read(n, skip = true) }
        outputStreamSubscribe { (it as Output).subscribe() }
        outputStreamCheckWrite { (it as Output).checkWrite() }
        outputStreamWrite { output, data -> (output as Output).write(data, false) }
        outputStreamBlockingWriteAndFlush { output, data -> (output as Output).write(data, true) }
        outputStreamFlush { (it as Output).io { Unit } }
        outputStreamBlockingFlush { (it as Output).io { Unit } }
        outputStreamWriteZeroes { output, n -> (output as Output).zeros(n, false) }
        outputStreamBlockingWriteZeroesAndFlush { output, n -> (output as Output).zeros(n, true) }
        outputStreamSplice { output, input, n -> (output as Output).splice(input as Input, n) }
        outputStreamBlockingSplice { output, input, n -> (output as Output).splice(input as Input, n) }
    }
}
