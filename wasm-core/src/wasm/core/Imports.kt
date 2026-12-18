package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.frozen

/**
 * Resolved imports supplied by the host or linker. Each binding list is copied
 * on construction. The imported objects themselves keep their original identity.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class ResolvedImports(
    functions: List<HostImport> = emptyList(),
    memories: List<MemoryInstance> = emptyList(),
    tables: List<TableInstance> = emptyList(),
    globals: List<GlobalInstance> = emptyList(),
    tags: List<TagInstance> = emptyList(),
) {
    public val functions: List<HostImport> = functions.freezeBindings()
    public val memories: List<MemoryInstance> = memories.freezeBindings()
    public val tables: List<TableInstance> = tables.freezeBindings()
    public val globals: List<GlobalInstance> = globals.freezeBindings()
    public val tags: List<TagInstance> = tags.freezeBindings()

    @InternalKwasmApi
    public val aliases: ImportAliases = ImportAliases.of(this)
}

private fun <T> List<T>.freezeBindings(): List<T> = if (isEmpty()) emptyList() else frozen()

/**
 * Host-provided function callable from WebAssembly. The host may trap by
 * throwing [ExecutionTrap].
 *
 * Host code inherits the runtime's snapshot execution gate. Replacing the
 * coroutine [kotlin.coroutines.ContinuationInterceptor] (for example with
 * `withContext(Dispatchers.IO)`) temporarily leaves that gate. A switched
 * block may perform I/O, but must not read or mutate guest/store state or
 * registered snapshot-participant state. Apply its result only after returning
 * to this host function's inherited continuation, which is gated again.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface HostFunction {
    public suspend fun call(args: List<Value>): List<Value>
}

/**
 * Context supplied to a [CallerAwareHostFunction].
 *
 * [caller] is the guest instance that executed the import. It can be used to
 * resolve caller-owned memories and other exports without attaching mutable
 * guest state to a reusable host registration. [functionIndex] is the
 * absolute function index in that caller.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class HostCallContext internal constructor(
    public val caller: Instance,
    public val functionIndex: Int,
)

/**
 * Host function that needs access to the guest instance executing the import.
 *
 * Prefer this only for ABIs whose pointer arguments address caller-owned
 * memory. Ordinary scalar host functions should continue to use
 * [HostFunction].
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface CallerAwareHostFunction {
    public suspend fun call(context: HostCallContext, args: List<Value>): List<Value>
}

/** Call a host-imported function by absolute index. */
internal suspend fun Instance.callHost(absIndex: Int, args: List<Value>): List<Value> {
    val function = imports.functions[absIndex].fn
    return if (function is CallerAwareHostFunctionAdapter) {
        function.delegate.call(
            context = HostCallContext(this, absIndex),
            args = args,
        )
    } else {
        function.call(args)
    }
}

private class CallerAwareHostFunctionAdapter(
    val delegate: CallerAwareHostFunction,
) : HostFunction {
    override suspend fun call(args: List<Value>): List<Value> =
        error(
            "caller-aware host function requires Instance.callHost; " +
                "it cannot be invoked through HostImport.fn directly",
        )
}

/** Result of a host function that may have a typed signature. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class HostImport(
    type: FuncType,
    public val guestAddress: GuestFunctionAddress? = null,
    public val fn: HostFunction,
) {
    // Module-owned declarations are already frozen and carry group identity.
    public val type: FuncType = if (type.definitionIndex >= 0) type else type.frozenAt(-1)

    internal var typeContext: Module? = null
        private set

    public constructor(type: FuncType, fn: HostFunction) : this(type, null, fn)

    public constructor(type: FuncType, fn: CallerAwareHostFunction) :
        this(type, null, CallerAwareHostFunctionAdapter(fn))

    internal constructor(
        type: FuncType,
        guestAddress: GuestFunctionAddress?,
        typeContext: Module?,
        fn: HostFunction,
    ) : this(type, guestAddress, fn) {
        this.typeContext = typeContext
    }

    internal fun resolvedTypeContext(importer: Module): Module? {
        guestAddress?.let { return it.instance.functionTypeContext(it.functionIndex) }
        // A host can bind the exact signature returned by importer.functionType().
        // A matching numeric index alone says nothing about a different type space.
        return typeContext ?: importer.takeIf { it.types.getOrNull(type.definitionIndex) === type }
    }
}

/** Direct cross-instance guest function address retained by [Linker]. */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class GuestFunctionAddress(
    public val instance: Instance,
    public val functionIndex: Int,
)
