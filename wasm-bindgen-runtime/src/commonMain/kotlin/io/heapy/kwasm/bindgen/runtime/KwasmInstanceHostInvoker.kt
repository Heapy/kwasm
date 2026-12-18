package io.heapy.kwasm.bindgen.runtime

import io.heapy.kwasm.ExportedFunction
import io.heapy.kwasm.Instance
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.bindgen.WasmGuestRuntimeAbi
import io.heapy.kwasm.bindgen.WasmGuestRuntimeLimits
import io.heapy.kwasm.bindgen.WasmGuestRuntimeRequestCodec
import io.heapy.kwasm.bindgen.WasmHostInvoker
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A required guest export, signature, pointer, or ownership rule is invalid. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class KwasmBindgenContractException(
    public val contractElement: String,
    detail: String,
) : IllegalStateException("Invalid kwasm bindgen contract for $contractElement: $detail")

/** Both directions of a call must use the same wasm32 memory. */
internal fun Instance.requireBindgenMemory(contractElement: String? = null): MemoryInstance {
    val legacy = exportedMemory(WasmGuestRuntimeAbi.LEGACY_MEMORY_EXPORT)
    val memory = legacy ?: exportedMemory(WasmGuestRuntimeAbi.MEMORY_EXPORT)
        ?: wasmJsMemory()
        ?: throw KwasmBindgenContractException(
            contractElement ?: WasmGuestRuntimeAbi.MEMORY_EXPORT,
            "missing wasm32 memory export '${WasmGuestRuntimeAbi.MEMORY_EXPORT}' " +
                "(or legacy '${WasmGuestRuntimeAbi.LEGACY_MEMORY_EXPORT}') or wasmJs intrinsics.memory import",
        )
    if (memory.indexType != IndexType.I32) {
        throw KwasmBindgenContractException(
            contractElement ?: if (legacy != null) {
                WasmGuestRuntimeAbi.LEGACY_MEMORY_EXPORT
            } else {
                WasmGuestRuntimeAbi.MEMORY_EXPORT
            },
            "memory64 is not supported by bindgen version ${WasmGuestRuntimeAbi.VERSION}",
        )
    }
    return memory
}

private fun Instance.wasmJsMemory(): MemoryInstance? {
    // Kotlin 2.5's wasmJs loader supplies both a global and a memory named
    // intrinsics.memory. Only accept that memory when it is unambiguous.
    if (memories.size != 1 || imports.memories.isEmpty()) return null
    val binding = module.imports.firstOrNull { it.desc is ImportDesc.Memory } ?: return null
    return memories.single().takeIf { binding.module == "intrinsics" && binding.field == "memory" }
}

/**
 * Bridge used only for non-suspending generated boundary functions.
 *
 * Suspend boundary functions bypass this bridge. Non-suspending clients
 * must run on a thread where blocking cannot prevent guest progress.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface WasmBlockingBridge {
    public fun execute(block: suspend () -> ByteArray): ByteArray
}

private val defaultBlockingBridge = WasmBlockingBridge { block -> runBlocking { block() } }

/** Create the JVM or Native adapter passed to a generated host client. Prefer suspend calls on UI threads. */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun Instance.asBindgenHostInvoker(
    limits: WasmGuestRuntimeLimits = WasmGuestRuntimeLimits(),
    blockingBridge: WasmBlockingBridge = defaultBlockingBridge,
): KwasmInstanceHostInvoker = KwasmInstanceHostInvoker(this, blockingBridge, limits)

/**
 * Concrete [WasmHostInvoker] backed by a kwasm [Instance].
 *
 * Construction validates the complete version 1 guest export contract.
 * Calls are serialized because an [Instance]'s store is coroutine-confined and
 * non-reentrant. Guest traps and host cancellation propagate unchanged.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class KwasmInstanceHostInvoker(
    private val instance: Instance,
    private val blockingBridge: WasmBlockingBridge,
    private val limits: WasmGuestRuntimeLimits = WasmGuestRuntimeLimits(),
) : WasmHostInvoker {
    private val memory: MemoryInstance = instance.requireBindgenMemory()
    private val allocateFunction: ExportedFunction = requireFunction(
        WasmGuestRuntimeAbi.ALLOCATE_EXPORT,
        params = listOf(ValType.I32),
        results = listOf(ValType.I32),
    )
    private val freeFunction: ExportedFunction = requireFunction(
        WasmGuestRuntimeAbi.FREE_EXPORT,
        params = listOf(ValType.I32, ValType.I32),
        results = emptyList(),
    )
    private val invokeFunction: ExportedFunction = requireFunction(
        WasmGuestRuntimeAbi.INVOKE_EXPORT,
        params = listOf(ValType.I32, ValType.I32),
        results = listOf(ValType.I64),
    )
    private val callMutex: Mutex = Mutex()

    override fun invoke(
        boundary: String,
        function: String,
        arguments: ByteArray,
    ): ByteArray = blockingBridge.execute {
        invokeSuspend(boundary, function, arguments)
    }

    override suspend fun invokeSuspend(
        boundary: String,
        function: String,
        arguments: ByteArray,
    ): ByteArray = callMutex.withLock {
        invokeLocked(boundary, function, arguments)
    }

    private suspend fun invokeLocked(
        boundary: String,
        function: String,
        arguments: ByteArray,
    ): ByteArray {
        val request = WasmGuestRuntimeRequestCodec.encode(boundary, function, arguments, limits)
        var requestRegion: GuestRegion? = null
        var resultRegion: GuestRegion? = null
        var primaryFailure: Throwable? = null

        try {
            requestRegion = allocate(request.size, "request allocation")
            request.copyInto(
                destination = memory.data(),
                destinationOffset = requestRegion.pointer,
            )

            val packedResult = requireI64Result(
                function = invokeFunction,
                arguments = listOf(
                    Value.I32(requestRegion.pointer),
                    Value.I32(requestRegion.length),
                ),
                contractElement = WasmGuestRuntimeAbi.INVOKE_EXPORT,
            )
            val candidate = decodeResultRegion(packedResult)
            requireDisjointAllocations(requestRegion, candidate)
            requireRegionInMemory(candidate, "result allocation")
            resultRegion = candidate
            limits.requireResultSize(candidate.length)

            return memory.data().copyOfRange(
                fromIndex = candidate.pointer,
                toIndex = candidate.pointer + candidate.length,
            )
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val cleanupFailures = mutableListOf<Throwable>()
            resultRegion?.let { region ->
                try {
                    release(region)
                } catch (failure: Throwable) {
                    cleanupFailures += failure
                }
            }
            requestRegion?.let { region ->
                try {
                    release(region)
                } catch (failure: Throwable) {
                    cleanupFailures += failure
                }
            }

            if (primaryFailure != null) {
                cleanupFailures.forEach(primaryFailure::addSuppressed)
            } else if (cleanupFailures.isNotEmpty()) {
                val cleanupFailure = cleanupFailures.first()
                cleanupFailures.drop(1).forEach(cleanupFailure::addSuppressed)
                throw cleanupFailure
            }
        }
    }

    private suspend fun allocate(size: Int, contractElement: String): GuestRegion {
        val pointer = requireI32Result(
            function = allocateFunction,
            arguments = listOf(Value.I32(size)),
            contractElement = WasmGuestRuntimeAbi.ALLOCATE_EXPORT,
        )
        val region = GuestRegion(pointer = pointer, length = size)
        requireRegionInMemory(region, contractElement)
        return region
    }

    private suspend fun release(region: GuestRegion) {
        val results = freeFunction.invoke(
            arguments = listOf(Value.I32(region.pointer), Value.I32(region.length)),
        )
        if (results.isNotEmpty()) {
            throw KwasmBindgenContractException(
                WasmGuestRuntimeAbi.FREE_EXPORT,
                "expected no results, received ${results.size}",
            )
        }
    }

    private suspend fun requireI32Result(
        function: ExportedFunction,
        arguments: List<Value>,
        contractElement: String,
    ): Int {
        val results = function.invoke(arguments)
        val result = results.singleOrNull() as? Value.I32
            ?: throw KwasmBindgenContractException(
                contractElement,
                "expected one i32 result, received ${results.describe()}",
            )
        if (result.v < 0) {
            throw KwasmBindgenContractException(
                contractElement,
                "returned pointer ${result.v.toUInt()} outside this backend's address space",
            )
        }
        return result.v
    }

    private suspend fun requireI64Result(
        function: ExportedFunction,
        arguments: List<Value>,
        contractElement: String,
    ): Long {
        val results = function.invoke(arguments)
        return (results.singleOrNull() as? Value.I64)?.v
            ?: throw KwasmBindgenContractException(
                contractElement,
                "expected one i64 result, received ${results.describe()}",
            )
    }

    private fun decodeResultRegion(packed: Long): GuestRegion {
        val bits = packed.toULong()
        val pointer = bits and UINT32_MASK
        val length = bits shr 32
        if (pointer > Int.MAX_VALUE.toULong()) {
            throw KwasmBindgenContractException(
                WasmGuestRuntimeAbi.INVOKE_EXPORT,
                "returned pointer $pointer outside this backend's address space",
            )
        }
        if (length > Int.MAX_VALUE.toULong()) {
            throw KwasmBindgenContractException(
                WasmGuestRuntimeAbi.INVOKE_EXPORT,
                "returned length $length outside this backend's address space",
            )
        }
        return GuestRegion(pointer.toInt(), length.toInt())
    }

    private fun requireRegionInMemory(region: GuestRegion, contractElement: String) {
        val byteSize = memory.byteSize
        if (
            region.pointer > byteSize ||
            region.length > byteSize - region.pointer
        ) {
            throw KwasmBindgenContractException(
                contractElement,
                "region [${region.pointer}, ${region.endExclusive}) exceeds " +
                    "linear memory size $byteSize",
            )
        }
    }

    private fun requireDisjointAllocations(request: GuestRegion, result: GuestRegion) {
        val overlaps =
            request.pointer == result.pointer ||
                (
                    request.pointer.toLong() < result.endExclusive &&
                        result.pointer.toLong() < request.endExclusive
                    )
        if (overlaps) {
            throw KwasmBindgenContractException(
                WasmGuestRuntimeAbi.INVOKE_EXPORT,
                "result allocation [${result.pointer}, ${result.endExclusive}) overlaps " +
                    "request allocation [${request.pointer}, ${request.endExclusive})",
            )
        }
    }

    private fun requireFunction(
        name: String,
        params: List<ValType>,
        results: List<ValType>,
    ): ExportedFunction {
        val function = instance.exportedFunction(name)
            ?: throw KwasmBindgenContractException(
                name,
                if (instance.export(name) == null) {
                    "required function export is missing"
                } else {
                    "export is not a function"
                },
            )
        if (function.type.params != params || function.type.results != results) {
            throw KwasmBindgenContractException(
                name,
                "expected (func${params.describeTypes("param")}${results.describeTypes("result")}), " +
                    "received ${function.type}",
            )
        }
        return function
    }

    private data class GuestRegion(
        val pointer: Int,
        val length: Int,
    ) {
        val endExclusive: Long
            get() = pointer.toLong() + length
    }

    private companion object {
        val UINT32_MASK: ULong = 0xFFFF_FFFFuL
    }
}

private fun List<Value>.describe(): String =
    if (isEmpty()) "no results" else joinToString(prefix = "[", postfix = "]")

private fun List<ValType>.describeTypes(kind: String): String =
    joinToString(separator = "") { " ($kind $it)" }
