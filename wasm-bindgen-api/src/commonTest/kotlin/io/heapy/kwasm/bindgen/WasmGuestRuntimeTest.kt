package io.heapy.kwasm.bindgen

import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WasmGuestRuntimeTest {
    @Test
    fun wireLimitsMeasureUtf8BytesAndApplyBeforeCopying() {
        val limits = WasmGuestRuntimeLimits(2, 1, 0, 0)
        fun encode(name: String, function: String, args: ByteArray = byteArrayOf()) =
            WasmGuestRuntimeRequestCodec.encode(name, function, args, limits)

        val bytes = encode("λ", "f")
        assertEquals(23, bytes.size)
        assertEquals("λ", WasmGuestRuntimeRequestCodec.decode(bytes, limits).boundary)
        val name = assertFailsWith<WasmBindgenLimitExceeded> { encode("λa", "f") }
        assertEquals("maxBoundaryNameBytes", name.limit)
        assertEquals(3L, name.actual)
        assertEquals(2L, name.maximum)
        assertEquals("maxFunctionNameBytes", assertFailsWith<WasmBindgenLimitExceeded> {
            encode("λ", "λ")
        }.limit)
        assertEquals("maxArgumentsBytes", assertFailsWith<WasmBindgenLimitExceeded> {
            encode("λ", "f", byteArrayOf(1))
        }.limit)
        limits.requireResultSize(0)
        assertEquals("maxResultBytes", assertFailsWith<WasmBindgenLimitExceeded> {
            limits.requireResultSize(1)
        }.limit)
    }

    @Test
    fun requestEnvelopeRoundTripsStrictRoutingAndArguments() {
        val arguments = WasmAbiCodec.encode(
            WasmAbiValue.Int32(7),
            WasmAbiValue.Utf8("hello"),
        )

        val encoded = WasmGuestRuntimeRequestCodec.encode(
            boundary = "test:guest",
            function = "greet",
            arguments = arguments,
        )
        val decoded = WasmGuestRuntimeRequestCodec.decode(encoded)

        assertEquals("test:guest", decoded.boundary)
        assertEquals("greet", decoded.function)
        assertContentEquals(arguments, decoded.arguments)
    }

    // The guest registry lives for the process, including repeated Native test runs.
    private object TestRoutes {
        val echo = WasmExportBinding(
            boundary = "test:registry:immediate",
            function = "echo",
            isSuspend = true,
        ) { arguments -> arguments + 42 }

        val suspending = WasmExportBinding(
            boundary = "test:registry:suspends",
            function = "wait",
            isSuspend = true,
        ) { suspendCoroutine<ByteArray> { } }

        init {
            WasmGuestExportRegistry.install(listOf(echo, suspending))
        }
    }

    @Test
    fun registryDispatchesImmediateSuspendHandler() {
        val route = TestRoutes.echo
        assertContentEquals(
            byteArrayOf(1, 2, 42),
            WasmGuestExportRegistry.dispatchBlocking(
                boundary = route.boundary,
                function = route.function,
                arguments = byteArrayOf(1, 2),
            ),
        )
    }

    @Test
    fun registryRejectsGuestImplementationThatActuallySuspends() {
        val route = TestRoutes.suspending
        assertFailsWith<WasmGuestSuspensionNotSupportedException> {
            WasmGuestExportRegistry.dispatchBlocking(
                boundary = route.boundary,
                function = route.function,
                arguments = byteArrayOf(),
            )
        }
    }

    @Test
    fun registryRejectsReplacementAndPreservesTheOriginalHandler() {
        val route = TestRoutes.echo
        val replacement = WasmExportBinding(route.boundary, route.function, route.isSuspend) { byteArrayOf(0) }
        assertFailsWith<IllegalArgumentException> {
            WasmGuestExportRegistry.install(listOf(replacement))
        }
        assertContentEquals(
            byteArrayOf(42),
            WasmGuestExportRegistry.dispatchBlocking(route.boundary, route.function, byteArrayOf()),
        )
    }

    @Test
    fun decodeRegionChecksLengthsWithinTheSuppliedRangeAndOwnsItsArguments() {
        val message = WasmGuestRuntimeRequestCodec.encode("é", "run", byteArrayOf(2, 3))
        val bytes = ByteArray(message.size + 5) { -1 }
        val limits = WasmGuestRuntimeLimits(maxBoundaryNameBytes = 2, maxFunctionNameBytes = 3, maxArgumentsBytes = 2)
        fun decode(start: Int, length: Int) = WasmGuestRuntimeRequestCodec.decodeRegion(bytes, start, length, limits)

        for (start in listOf(0, 3, 5)) {
            message.copyInto(bytes, start)
            for (length in 0 until message.size) {
                assertFailsWith<WasmGuestRuntimeProtocolException> { decode(start, length) }
            }
            assertFailsWith<WasmGuestRuntimeProtocolException> { decode(start, message.size + 1) }
            val decoded = decode(start, message.size)
            bytes.fill(0)
            assertEquals("é", decoded.boundary)
            assertEquals("run", decoded.function)
            assertContentEquals(byteArrayOf(2, 3), decoded.arguments)
        }
        for ((start, length) in listOf(
            -1 to message.size, 1 to -1, 6 to message.size, 1 to Int.MAX_VALUE, Int.MAX_VALUE to 20,
        )) {
            assertFailsWith<WasmGuestRuntimeProtocolException> { decode(start, length) }
        }
        message.copyInto(bytes, 3)
        bytes[3 + WasmGuestRuntimeAbi.REQUEST_HEADER_SIZE] = 0xff.toByte()
        assertFailsWith<WasmGuestRuntimeProtocolException> { decode(3, message.size) }
    }

    @Test
    fun decoderRejectsNonCanonicalEnvelope() {
        val encoded = WasmGuestRuntimeRequestCodec.encode(
            boundary = "test:guest",
            function = "greet",
            arguments = byteArrayOf(),
        )
        encoded[5] = 1

        assertFailsWith<WasmGuestRuntimeProtocolException> {
            WasmGuestRuntimeRequestCodec.decode(encoded)
        }
    }
}
