package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.*
import io.heapy.kwasm.wasi.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun ByteArray.elements(): List<Any?> = ByteElements(this)
internal fun List<Any?>.bytes(): ByteArray =
    if (this is ByteElements) bytes else ByteArray(size) { (this[it] as Int).toByte() }

/** A reader and a separate completion future, as returned by the 0.3 stream APIs. */
internal class ReadOperation(
    private val failure: (Exception) -> ComponentVariant,
    private val release: suspend () -> Unit = {},
    private val read: suspend (Int) -> List<Any?>?,
) : ComponentStream {
    private val completion = CompletableDeferred<ComponentVariant>()
    val future = object : ComponentFuture {
        override suspend fun await(): Any? = completion.await()
    }
    fun pair(): List<Any?> = listOf(this, future)

    override suspend fun read(maxElements: Int): List<Any?>? {
        if (completion.isCompleted) return null
        if (maxElements == 0) return emptyList()
        return try {
            read.invoke(maxElements).also { if (it == null) finish(ok()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (trap: ComponentTrap) {
            throw trap
        } catch (error: Exception) {
            finish(failure(error))
            null
        }
    }

    private suspend fun finish(status: ComponentVariant) {
        if (completion.complete(status)) release()
    }

    override suspend fun drop() { finish(ok()) }
}

internal fun Host.readBytes(
    source: WasiInput,
    failure: (Exception) -> ComponentVariant,
    release: suspend () -> Unit = {},
): List<Any?> = ReadOperation(failure, release) { maximum ->
    val size = minOf(maximum, transferLimit)
    if (size == 0) throw WasiFileSystemException(WasiErrno.TOOBIG)
    val bytes = source.read(size)
    if (bytes.size > size) throw ComponentTrap("input exceeded read bound")
    if (bytes.isEmpty()) null else bytes.elements()
}.pair()

/** Ownership has already crossed the ABI when the scheduler checks the host task limit. */
internal suspend fun ownedFuture(
    onRejected: suspend () -> Unit,
    block: suspend () -> Any?,
): ComponentFuture = try {
    componentFuture(block)
} catch (failure: Throwable) {
    try {
        withContext(NonCancellable) { onRejected() }
    } catch (cleanup: Throwable) {
        failure.addSuppressed(cleanup)
    }
    throw failure
}

internal suspend fun Host.writeBytes(
    source: ComponentStream,
    target: WasiOutput,
    failure: (Exception) -> ComponentVariant,
    release: suspend () -> Unit = {},
): ComponentFuture {
    suspend fun close() {
        try { source.drop() } finally { release() }
    }
    return ownedFuture(::close) {
        try {
            val maximum = minOf(transferLimit, 65536)
            if (maximum == 0) throw WasiFileSystemException(WasiErrno.TOOBIG)
            source.consume(maximum) { next ->
                if (next.size !in 1..maximum) throw ComponentTrap("invalid stream chunk")
                target.writeAll(next.bytes())
            }
            ok()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (trap: ComponentTrap) {
            throw trap
        } catch (error: Exception) {
            failure(error)
        } finally {
            withContext(NonCancellable) { close() }
        }
    }
}

internal fun cliFailure(error: Exception): ComponentVariant =
    err(when ((error as? WasiFileSystemException)?.errno) {
        WasiErrno.PIPE -> "pipe"
        WasiErrno.ILSEQ -> "illegal-byte-sequence"
        else -> "io"
    })
