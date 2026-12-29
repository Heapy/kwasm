package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.frozen

/**
 * Resolved imports supplied by the host or linker. Each binding list is copied
 * on construction. The imported objects themselves keep their original identity.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class ResolvedImports(
    functions: List<FunctionBinding> = emptyList(),
    memories: List<MemoryInstance> = emptyList(),
    tables: List<TableInstance> = emptyList(),
    globals: List<GlobalInstance> = emptyList(),
    tags: List<TagInstance> = emptyList(),
) {
    public val functions: List<FunctionBinding> = functions.freezeBindings()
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

/** Every imported function is either a host entry or a direct address in the same store. */
@ExperimentalKwasmApi
public sealed interface FunctionBinding {
    public val type: FuncType
}

/** A terminal guest address. Re-exporting a function preserves its defining instance. */
@ExperimentalKwasmApi
public class GuestFunctionAddress internal constructor(
    public val instance: Instance,
    public val functionIndex: Int,
) : FunctionBinding {
    override val type: FuncType get() = instance.functionType(functionIndex)
    internal val typeContext: Module? get() = instance.functionTypeContext(functionIndex)
}

private fun interface HostEntry {
    suspend fun call(caller: Instance, functionIndex: Int, args: List<Value>): List<Value>
}

private class ConstantI32(val result: Value.I32) : HostEntry {
    override suspend fun call(caller: Instance, functionIndex: Int, args: List<Value>) = listOf(result)
}

@ExperimentalKwasmApi
public class HostImport private constructor(
    type: FuncType,
    private val typeContext: Module?,
    private val entry: HostEntry,
) : FunctionBinding {
    // Module-owned declarations are already frozen and carry group identity.
    override val type: FuncType = if (type.definitionIndex >= 0) type else type.frozenAt(-1)

    public constructor(type: FuncType, fn: HostFunction) : this(type, null, { _, _, args -> fn.call(args) })

    public constructor(type: FuncType, fn: CallerAwareHostFunction) :
        this(type, null, { caller, index, args -> fn.call(HostCallContext(caller, index), args) })

    /** Cross-store calls use the source store's entry protocol and its own guest stack. */
    internal constructor(target: GuestFunctionAddress) :
        this(target.type, target.typeContext, { _, _, args ->
            target.instance.invokeFunction(target.functionIndex, args)
        })

    internal suspend fun call(caller: Instance, index: Int, args: List<Value>): List<Value> =
        entry.call(caller, index, args)

    internal val constantI32: Value.I32? get() = (entry as? ConstantI32)?.result

    public companion object {
        /** An immutable () -> i32 binding. Compiled guests can elide the host transition for this exact entry. */
        @InternalKwasmApi
        public fun constantI32(value: Int): HostImport =
            HostImport(FuncType(emptyList(), listOf(ValType.I32)), null, ConstantI32(Value.I32(value)))
    }

    internal fun resolvedTypeContext(importer: Module): Module? =
        typeContext ?: importer.takeIf { it.types.getOrNull(type.definitionIndex) === type }
}

internal suspend fun Instance.callHost(absIndex: Int, args: List<Value>): List<Value> =
    (imports.functions[absIndex] as HostImport).call(this, absIndex, args)
