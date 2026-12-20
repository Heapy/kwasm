package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.CallerAwareHostFunction
import io.heapy.kwasm.HostCallContext
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostRestoreTarget
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstanceScopedHostSnapshotParticipant
import io.heapy.kwasm.Linker
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.bindgen.WasmBindgenLimitExceeded
import io.heapy.kwasm.bindgen.WasmGuestBindingNotInstalledException
import io.heapy.kwasm.bindgen.WasmGuestRuntimeAbi
import io.heapy.kwasm.bindgen.WasmGuestRuntimeLimits
import io.heapy.kwasm.bindgen.WasmGuestRuntimeProtocolException
import io.heapy.kwasm.bindgen.WasmGuestRuntimeRequestCodec
import io.heapy.kwasm.bindgen.WasmImportBinding
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Resource limits for generated guest-to-host import calls.
 *
 * [request] bounds the decoded KWRQ names, arguments, and result. A result
 * occupies one [maxPendingCalls] slot after `begin` returns and until `finish`
 * copies or cancels it.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class KwasmBindgenHostImportLimits(
    public val request: WasmGuestRuntimeLimits = WasmGuestRuntimeLimits(),
    public val maxPendingCalls: Int = 1_024,
    /**
     * Maximum encoded bytes retained by one instance's pending-call table.
     *
     * The limit includes the versioned snapshot header and entry metadata, so
     * capture never needs to allocate an unbounded intermediate payload.
     */
    public val maxPendingStateBytes: Int = 64 * 1024 * 1024,
) {
    init {
        require(maxPendingCalls > 0) { "maxPendingCalls must be positive" }
        require(maxPendingStateBytes >= PENDING_SNAPSHOT_HEADER_SIZE) {
            "maxPendingStateBytes must fit the bindgen snapshot header"
        }
    }

    private companion object {
        const val PENDING_SNAPSHOT_HEADER_SIZE: Int = 16
    }
}

/**
 * Stateful registration for generated [WasmImportBinding] implementations.
 *
 * The two raw imports are installed under `kwasm:bindgen/v1`:
 *
 * - `begin(i32, i32) -> i64` copies and decodes one caller-memory request,
 *   invokes exactly one binding, and retains its encoded result.
 * - `finish(i32, i32, i32) -> i32` copies and consumes that result, or
 *   consumes it without copying for the `(id, 0, 0)` cancellation form.
 *
 * One registry may be installed into a linker used for multiple instances.
 * Each caller owns a separate table of IDs. The store limits their aggregate
 * count and payload bytes across registries.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class KwasmBindgenHostImportRegistry(
    bindings: List<WasmImportBinding>,
    private val limits: KwasmBindgenHostImportLimits = KwasmBindgenHostImportLimits(),
) {
    private val routes: Map<Route, WasmImportBinding> = buildRoutes(bindings)
    private val participantOwner: Any = Any()

    private val beginImport: HostImport = HostImport(
        type = BEGIN_TYPE,
        fn = CallerAwareHostFunction(::begin),
    )
    private val finishImport: HostImport = HostImport(
        type = FINISH_TYPE,
        fn = CallerAwareHostFunction(::finish),
    )

    /** Install this registry's exact version 1 imports into [linker]. */
    public fun define(linker: Linker): Linker =
        linker
            .define(
                WasmGuestRuntimeAbi.HOST_IMPORT_MODULE,
                WasmGuestRuntimeAbi.HOST_BEGIN_IMPORT,
                io.heapy.kwasm.ExternalValue.Function(beginImport),
            )
            .define(
                WasmGuestRuntimeAbi.HOST_IMPORT_MODULE,
                WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                io.heapy.kwasm.ExternalValue.Function(finishImport),
            )

    /**
     * Attach snapshot safety state to [caller]'s store.
     *
     * Normal calls attach automatically. Call this during target setup before
     * restoring a snapshot made after the registry has previously been used,
     * so the target store has the same host-participant identity.
     */
    public fun attach(caller: Instance) {
        ensureSnapshotParticipant(caller)
    }

    /**
     * Release every retained result belonging to [caller].
     *
     * Generated glue normally releases each result through `finish`; this is
     * the host lifecycle escape hatch when an instance is abandoned.
     */
    public suspend fun cancelPendingCalls(caller: Instance): Int =
        withContext(NonCancellable) {
            findSnapshotParticipant(caller)?.cancel() ?: 0
        }

    private suspend fun begin(
        context: HostCallContext,
        arguments: List<Value>,
    ): List<Value> {
        val snapshotParticipant = ensureSnapshotParticipant(context.caller)
        val requestPointer = arguments.requireI32(0, "begin request pointer")
        val requestSize = arguments.requireI32(1, "begin request size")
        val memory = context.caller.requireBindgenMemory("caller memory")
        memory.requireRegion(
            pointer = requestPointer,
            length = requestSize,
            contractElement = WasmGuestRuntimeAbi.HOST_BEGIN_IMPORT,
        )
        val request =
            try {
                limits.request.checkRequestLength(requestSize)
                memory.readRegion(requestPointer.toUInt().toLong(), requestSize) { bytes, offset, length ->
                    WasmGuestRuntimeRequestCodec.decodeRegion(bytes, offset, length, limits.request)
                }
            } catch (failure: WasmGuestRuntimeProtocolException) {
                throw KwasmBindgenContractException(
                    contractElement = WasmGuestRuntimeAbi.HOST_BEGIN_IMPORT,
                    detail = failure.message ?: "malformed KWRQ request",
                )
            }
        val binding = routes[Route(request.boundary, request.function)]
            ?: throw WasmGuestBindingNotInstalledException(
                boundary = request.boundary,
                function = request.function,
            )
        // A full table cannot accept even an empty result. Avoid invoking
        // a host handler with side effects when failure is already certain.
        snapshotParticipant.requireCapacity()
        val result = binding.invoke(request.arguments)
        limits.request.requireResultSize(result.size)
        val callId = snapshotParticipant.retain(result)
        val packed =
            (result.size.toULong() shl 32) or callId.toUInt().toULong()
        return listOf(Value.I64(packed.toLong()))
    }

    private suspend fun finish(
        context: HostCallContext,
        arguments: List<Value>,
    ): List<Value> = withContext(NonCancellable) {
        val callId = arguments.requireI32(0, "finish call id")
        val resultPointer = arguments.requireI32(1, "finish result pointer")
        val resultCapacity = arguments.requireI32(2, "finish result capacity")
        if (callId <= 0) {
            invalid(
                WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                "call id ${callId.toUInt()} is not a live bindgen call",
            )
        }

        val participant = findSnapshotParticipant(context.caller)
            ?: invalid(
                WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                "call id ${callId.toUInt()} is unknown for this caller",
            )
        participant.finish(
            callId = callId,
            resultPointer = resultPointer,
            resultCapacity = resultCapacity,
        )
    }

    private fun ensureSnapshotParticipant(
        caller: Instance,
    ): PendingSnapshotParticipant {
        findSnapshotParticipant(caller)?.let { return it }
        val participant = PendingSnapshotParticipant(caller)
        caller.store.registerHostSnapshotParticipant(caller, participant)
        return participant
    }

    private fun findSnapshotParticipant(caller: Instance): PendingSnapshotParticipant? {
        val participant = caller.store.hostSnapshotParticipant(
            id = SNAPSHOT_PARTICIPANT_ID,
            instance = caller,
        )
            ?: return null
        val pending = participant as? PendingSnapshotParticipant
            ?: throw SnapshotStateException(
                "host snapshot participant '$SNAPSHOT_PARTICIPANT_ID' is not a " +
                    "kwasm bindgen pending-result table",
            )
        if (pending.owner !== participantOwner) {
            throw SnapshotStateException(
                "this instance is already attached to a different bindgen host-import registry",
            )
        }
        pending.requireCaller(caller)
        return pending
    }

    private fun MemoryInstance.requireRegion(
        pointer: Int,
        length: Int,
        contractElement: String,
    ) {
        if (length < 0 || pointer.toUInt().toLong() + length > byteSize) {
            invalid(
                contractElement,
                "region [${pointer.toUInt()}, " +
                    "${pointer.toUInt().toULong() + length.toUInt().toULong()}) " +
                    "exceeds caller memory size $byteSize",
            )
        }
    }

    private fun List<Value>.requireI32(index: Int, contractElement: String): Int =
        (getOrNull(index) as? Value.I32)?.v
            ?: invalid(
                contractElement,
                "expected i32 argument ${index + 1}, received ${getOrNull(index)}",
            )

    private fun buildRoutes(bindings: List<WasmImportBinding>): Map<Route, WasmImportBinding> {
        val result = linkedMapOf<Route, WasmImportBinding>()
        bindings.forEach { binding ->
            val route = Route(binding.boundary, binding.function)
            if (result.put(route, binding) != null) {
                invalid(
                    contractElement = "host import bindings",
                    detail = "duplicate route '${binding.boundary}'/'${binding.function}'",
                )
            }
        }
        return result
    }

    private data class Route(
        val boundary: String,
        val function: String,
    )

    private data class PendingTableState(
        val nextCallId: Int = 1,
        val entries: Map<Int, ByteArray> = emptyMap(),
        val resultBytes: Long = 0,
    )

    private data class CallIdAllocation(
        val id: Int,
        val nextCallId: Int,
    )

    private inner class PendingSnapshotParticipant(
        private val caller: Instance,
    ) : InstanceScopedHostSnapshotParticipant {
        val owner: Any = participantOwner
        private val budget = caller.store.hostResults
        private val stateMutex: Mutex = Mutex()
        private val state: MutableStateFlow<PendingTableState> =
            MutableStateFlow(PendingTableState())

        override val id: String
            get() = SNAPSHOT_PARTICIPANT_ID

        fun requireCaller(instance: Instance) {
            if (caller !== instance) throw SnapshotStateException("bindgen table belongs to a different instance")
        }

        private fun publish(previous: PendingTableState, next: PendingTableState) {
            budget.record(next.entries.size - previous.entries.size, next.resultBytes - previous.resultBytes)
            state.value = next
        }

        fun requireCapacity() = requireCapacity(state.value, 0)

        private fun requireCapacity(current: PendingTableState, additionalBytes: Int) {
            if (current.entries.size >= limits.maxPendingCalls) {
                throw WasmBindgenLimitExceeded(
                    limit = "maxPendingCalls",
                    actual = current.entries.size.toLong() + 1,
                    maximum = limits.maxPendingCalls.toLong(),
                )
            }
            val projectedBytes = pendingPayloadSize(
                entryCount = current.entries.size + 1,
                resultBytes = current.resultBytes + additionalBytes,
            )
            if (projectedBytes > limits.maxPendingStateBytes) {
                throw WasmBindgenLimitExceeded(
                    limit = "maxPendingStateBytes",
                    actual = projectedBytes,
                    maximum = limits.maxPendingStateBytes.toLong(),
                )
            }
            budget.check(1, additionalBytes.toLong()) { name, actual, maximum ->
                throw WasmBindgenLimitExceeded(name, actual, maximum)
            }
        }

        suspend fun retain(bytes: ByteArray): Int {
            // Own the result before the first possible suspension. Recheck
            // capacity with the actual byte count when committing the entry.
            requireCapacity(state.value, bytes.size)
            val owned = bytes.copyOf()
            return stateMutex.withLock {
                val current = state.value
                requireCapacity(current, owned.size)
                val allocation = allocateCallId(current)
                val next = PendingTableState(
                    nextCallId = allocation.nextCallId,
                    entries = current.entries + (allocation.id to owned),
                    resultBytes = current.resultBytes + owned.size,
                )
                publish(current, next)
                allocation.id
            }
        }

        suspend fun finish(
            callId: Int,
            resultPointer: Int,
            resultCapacity: Int,
        ): List<Value> =
            stateMutex.withLock {
                val current = state.value
                val retained = current.entries[callId]
                if (retained == null) {
                    invalid(
                        WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                        "call id ${callId.toUInt()} is unknown for this caller",
                    )
                }

                if (resultPointer == 0 && resultCapacity == 0) {
                    publish(current, current.without(callId, retained.size))
                    return@withLock listOf(Value.I32(0))
                }
                if (resultCapacity < retained.size) {
                    invalid(
                        WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                        "result capacity ${resultCapacity.toUInt()} is smaller than " +
                            "the ${retained.size}-byte pending result",
                    )
                }

                val memory = caller.requireBindgenMemory("caller memory")
                memory.requireRegion(
                    pointer = resultPointer,
                    length = resultCapacity,
                    contractElement = WasmGuestRuntimeAbi.HOST_FINISH_IMPORT,
                )
                memory.store(resultPointer.toUInt().toLong(), retained)
                publish(current, current.without(callId, retained.size))
                listOf(Value.I32(retained.size))
            }

        suspend fun cancel(): Int = stateMutex.withLock {
            val current = state.value
            if (current.entries.isEmpty()) return@withLock 0
            publish(current, PendingTableState(nextCallId = current.nextCallId))
            current.entries.size
        }

        override fun capture(
            instance: Instance,
            hooks: HostSnapshotHooks?,
        ): ByteArray {
            requireCaller(instance)
            return encodePendingState(state.value)
        }

        override fun prepareRestore(
            payload: ByteArray,
            target: HostRestoreTarget,
            hooks: HostSnapshotHooks?,
        ): HostSnapshotRestore {
            requireCaller(target.instance)
            val current = state.value
            if (current.entries.isNotEmpty()) {
                throw SnapshotStateException(
                    "target bindgen host-import registry is not pristine; " +
                        "${current.entries.size} pending results must be released before restore",
                )
            }
            val decoded = decodePendingState(payload)
            return HostSnapshotRestore { publish(current, decoded) }
        }

        private fun PendingTableState.without(
            callId: Int,
            byteCount: Int,
        ): PendingTableState =
            PendingTableState(
                nextCallId = nextCallId,
                entries = entries - callId,
                resultBytes = resultBytes - byteCount,
            )

        private fun allocateCallId(current: PendingTableState): CallIdAllocation {
            var candidate = current.nextCallId
            var attempts = 0
            while (attempts <= current.entries.size) {
                val next = if (candidate == Int.MAX_VALUE) 1 else candidate + 1
                if (candidate !in current.entries) {
                    return CallIdAllocation(candidate, next)
                }
                candidate = next
                attempts++
            }
            throw WasmBindgenLimitExceeded(
                limit = "call id space",
                actual = current.entries.size.toLong() + 1,
                maximum = Int.MAX_VALUE.toLong(),
            )
        }

        private fun encodePendingState(captured: PendingTableState): ByteArray {
            val payloadSize = pendingPayloadSize(
                entryCount = captured.entries.size,
                resultBytes = captured.resultBytes,
            )
            if (payloadSize > limits.maxPendingStateBytes || payloadSize > Int.MAX_VALUE) {
                throw SnapshotStateException(
                    "bindgen pending-result state is $payloadSize bytes; " +
                        "maxPendingStateBytes is ${limits.maxPendingStateBytes}",
                )
            }
            val writer = BindgenStateWriter(payloadSize.toInt())
            writer.bytes(PENDING_SNAPSHOT_MAGIC)
            writer.u8(PENDING_SNAPSHOT_VERSION)
            writer.u8(0)
            writer.u16(0)
            writer.u32(captured.nextCallId)
            writer.u32(captured.entries.size)
            captured.entries.entries.sortedBy { it.key }.forEach { (callId, retained) ->
                writer.u8(TARGET_CALLER_ASSOCIATION)
                writer.u8(0)
                writer.u16(0)
                writer.u32(callId)
                writer.u32(retained.size)
                writer.bytes(retained)
            }
            return writer.result()
        }

        private fun decodePendingState(payload: ByteArray): PendingTableState {
            if (payload.size > limits.maxPendingStateBytes) {
                throw SnapshotFormatException(
                    "kwasm bindgen pending-state payload is ${payload.size} bytes; " +
                        "maxPendingStateBytes is ${limits.maxPendingStateBytes}",
                )
            }
            val reader = BindgenStateReader(payload)
            reader.requireMagic(PENDING_SNAPSHOT_MAGIC)
            val version = reader.u8("snapshot version")
            if (version != PENDING_SNAPSHOT_VERSION) {
                throw SnapshotFormatException(
                    "unsupported kwasm bindgen pending-state version $version",
                )
            }
            if (
                reader.u8("snapshot flags") != 0 ||
                reader.u16("snapshot reserved field") != 0
            ) {
                throw SnapshotFormatException(
                    "kwasm bindgen pending-state reserved fields must be zero",
                )
            }
            val nextCallId = reader.positiveInt("next call id")
            val count = reader.nonNegativeInt("pending result count")
            if (count > limits.maxPendingCalls) {
                throw SnapshotFormatException(
                    "kwasm bindgen pending result count $count exceeds " +
                        "maxPendingCalls ${limits.maxPendingCalls}",
                )
            }
            val minimumEntryBytes = count.toLong() * PENDING_SNAPSHOT_ENTRY_SIZE
            if (count == 0) reader.requireEnd()
            if (minimumEntryBytes > reader.remaining.toLong()) {
                throw SnapshotFormatException(
                    "truncated kwasm bindgen pending-state entry table",
                )
            }

            // The remaining wire bytes contain one fixed header per entry plus the results.
            // Check the entire incoming table before copying the first owned payload.
            budget.check(count, reader.remaining - minimumEntryBytes) { name, actual, maximum ->
                throw SnapshotStateException("bindgen restore exceeds $name ($actual > $maximum)")
            }
            val entries = linkedMapOf<Int, ByteArray>()
            var resultBytes = 0L
            repeat(count) { entryIndex ->
                val association = reader.u8("entry $entryIndex caller association")
                if (association != TARGET_CALLER_ASSOCIATION) {
                    throw SnapshotFormatException(
                        "entry $entryIndex has foreign caller association $association",
                    )
                }
                if (
                    reader.u8("entry $entryIndex flags") != 0 ||
                    reader.u16("entry $entryIndex reserved field") != 0
                ) {
                    throw SnapshotFormatException(
                        "entry $entryIndex reserved fields must be zero",
                    )
                }
                val callId = reader.positiveInt("entry $entryIndex call id")
                if (callId in entries) {
                    throw SnapshotFormatException(
                        "duplicate kwasm bindgen pending call id $callId",
                    )
                }
                val resultSize = reader.nonNegativeInt("entry $entryIndex result size")
                if (resultSize > limits.request.maxResultBytes) {
                    throw SnapshotFormatException(
                        "entry $entryIndex result size $resultSize exceeds " +
                            "maxResultBytes ${limits.request.maxResultBytes}",
                    )
                }
                val bytes = reader.bytes(resultSize, "entry $entryIndex result")
                resultBytes += resultSize
                entries[callId] = bytes
            }
            reader.requireEnd()
            return PendingTableState(nextCallId, entries, resultBytes)
        }
    }

    private companion object {
        const val SNAPSHOT_PARTICIPANT_ID: String =
            "io.heapy.kwasm.bindgen.v1-pending-results"
        const val PENDING_SNAPSHOT_VERSION: Int = 1
        const val TARGET_CALLER_ASSOCIATION: Int = 1
        const val PENDING_SNAPSHOT_HEADER_SIZE: Int = 16
        const val PENDING_SNAPSHOT_ENTRY_SIZE: Int = 12
        val PENDING_SNAPSHOT_MAGIC: ByteArray =
            byteArrayOf('K'.code.toByte(), 'W'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte())
        val BEGIN_TYPE: FuncType = FuncType(
            params = listOf(ValType.I32, ValType.I32),
            results = listOf(ValType.I64),
        )
        val FINISH_TYPE: FuncType = FuncType(
            params = listOf(ValType.I32, ValType.I32, ValType.I32),
            results = listOf(ValType.I32),
        )

        fun pendingPayloadSize(entryCount: Int, resultBytes: Long): Long =
            PENDING_SNAPSHOT_HEADER_SIZE.toLong() +
                entryCount.toLong() * PENDING_SNAPSHOT_ENTRY_SIZE +
                resultBytes
    }
}

/**
 * Create and install a generated host-import registry into this linker.
 *
 * Use [KwasmBindgenHostImportRegistry] directly when the host needs the
 * explicit abandoned-instance cleanup API.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Linker.defineBindgenHostImports(
    bindings: List<WasmImportBinding>,
    limits: KwasmBindgenHostImportLimits = KwasmBindgenHostImportLimits(),
): Linker = KwasmBindgenHostImportRegistry(bindings, limits).define(this)

private fun invalid(contractElement: String, detail: String): Nothing =
    throw KwasmBindgenContractException(contractElement, detail)
