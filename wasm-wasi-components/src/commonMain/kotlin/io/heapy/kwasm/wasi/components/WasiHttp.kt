package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.component.ComponentTrap
import io.heapy.kwasm.component.ComponentVariant
import io.heapy.kwasm.wasi.BufferWasiOutput
import io.heapy.kwasm.wasi.ByteArrayWasiInput
import io.heapy.kwasm.wasi.WasiInput
import io.heapy.kwasm.wasi.WasiOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Dispatch is an explicit capability. A handler can be another component or a host transport. */
@ExperimentalKwasmApi
public fun interface WasiHttpHandler {
    public suspend fun handle(request: WasiHttpRequest): WasiHttpResponse
}

@ExperimentalKwasmApi
public class WasiHttp(
    public val client: WasiHttpHandler? = null,
    public val next: WasiHttpHandler? = null,
    public val maxHeaderBytes: Int = 65536,
    public val maxBodyBytes: Int = 64 * 1024 * 1024,
    public val forbiddenHeaders: Set<String> = setOf("connection", "keep-alive", "transfer-encoding", "upgrade"),
) {
    init { require(maxHeaderBytes >= 0 && maxBodyBytes >= 0) }
}

@ExperimentalKwasmApi
public typealias WasiHttpFields = List<Pair<String, ByteArray>>

/** Timeouts in nanoseconds, passed to the selected transport. */
@ExperimentalKwasmApi
public data class WasiHttpOptions(
    public val connect: ULong? = null,
    public val firstByte: ULong? = null,
    public val betweenBytes: ULong? = null,
)

@ExperimentalKwasmApi
public class WasiHttpRequest(
    public val method: String = "GET",
    public val pathWithQuery: String? = "/",
    public val scheme: String? = "http",
    public val authority: String? = "localhost",
    public val headers: WasiHttpFields = emptyList(),
    public val body: WasiHttpBody = WasiHttpBody(),
    public val options: WasiHttpOptions? = null,
)

@ExperimentalKwasmApi
public class WasiHttpResponse(
    public val status: Int = 200,
    public val headers: WasiHttpFields = emptyList(),
    public val body: WasiHttpBody = WasiHttpBody(),
)

@ExperimentalKwasmApi
public class WasiHttpException(public val error: ComponentVariant) : Exception(error.case)

internal fun httpFailure(code: String, payload: Any? = Unit): Nothing =
    throw WasiHttpException(ComponentVariant(code, payload))

internal fun Throwable.httpError(): ComponentVariant = when (this) {
    is WasiHttpException -> error
    is CancellationException, is ComponentTrap -> throw this
    else -> ComponentVariant("internal-error", option(null))
}

/** A single reader owns both contents and trailers. Drain it or call [close] to abandon it. */
@ExperimentalKwasmApi
public class WasiHttpBody(
    private val source: WasiInput = ByteArrayWasiInput(ByteArray(0)),
    private val finish: suspend () -> WasiHttpFields? = { null },
    private val release: suspend () -> Unit = {},
) : WasiInput {
    public constructor(bytes: ByteArray, trailers: WasiHttpFields? = null) : this(
        ByteArrayWasiInput(bytes), { trailers },
    )

    private var ended = false
    private var closed = false
    private var result: WasiHttpFields? = null
    private var complete = false

    override suspend fun read(maximumBytes: Int): ByteArray {
        require(maximumBytes >= 0)
        if (ended || maximumBytes == 0) return ByteArray(0)
        if (closed) httpFailure("connection-terminated")
        return try {
            source.read(minOf(maximumBytes, 65536)).also {
                if (it.size > minOf(maximumBytes, 65536)) throw ComponentTrap("HTTP input exceeded read bound")
                if (it.isEmpty()) ended = true
            }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    /** Available after EOF. Trailers carry the final result of a streaming transfer. */
    public suspend fun trailers(): WasiHttpFields? {
        if (complete) return result
        check(ended && !closed) { "read HTTP body to EOF before requesting trailers" }
        try {
            result = finish()
            complete = true
            return result
        } finally {
            close()
        }
    }

    public suspend fun transferTo(output: WasiOutput): WasiHttpFields? {
        try {
            while (true) {
                val data = read(65536)
                if (data.isEmpty()) return trailers()
                output.writeAll(data)
            }
        } finally {
            close()
        }
    }

    public suspend fun readAll(maxBytes: Int = 64 * 1024 * 1024): ByteArray {
        val out = BufferWasiOutput.bounded(maxBytes)
        transferTo(out)
        return out.bytes()
    }

    public suspend fun close() {
        if (!closed) {
            closed = true
            withContext(NonCancellable) { release() }
        }
    }
}
