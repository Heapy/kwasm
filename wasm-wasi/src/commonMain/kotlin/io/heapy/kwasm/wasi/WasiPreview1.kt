package io.heapy.kwasm.wasi

import io.heapy.kwasm.CallerAwareHostFunction
import io.heapy.kwasm.HostImport
import io.heapy.kwasm.HostRestoreTarget
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.HostSnapshotRestore
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstanceScopedHostSnapshotParticipant
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Module
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Stateful WASI Preview 1 host module.
 *
 * A host object represents one guest process: it owns the descriptor table and
 * is intentionally coroutine-confined just like a core [Store]. Nothing is
 * visible to the guest except [WasiConfig.preopens], [WasiConfig.sockets] and
 * the three configured standard streams.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class WasiPreview1(
    public val config: WasiConfig = WasiConfig(),
) {
    private var process: WasiProcess? = WasiProcess(config)
    private val bindings = mutableMapOf<String, HostImport>()
    private var owner: Instance? = null
    private var binding = false
    private val snapshotParticipant: InstanceScopedHostSnapshotParticipant =
        object : InstanceScopedHostSnapshotParticipant {
            override val id: String = "io.heapy.kwasm.wasi.preview1-descriptors"

            override fun capture(
                instance: Instance,
                hooks: HostSnapshotHooks?,
            ): ByteArray {
                requireAttachedInstance(instance)
                val process = requireOpen()
                return WasiSnapshotStateCodec.encode(process.descriptors.capture(hooks), process.vectorIo.pending)
            }

            override fun prepareRestore(
                payload: ByteArray,
                target: HostRestoreTarget,
                hooks: HostSnapshotHooks?,
            ): HostSnapshotRestore {
                requireAttachedInstance(target.instance)
                val process = requireOpen()
                process.descriptors.requirePristine()
                val state = WasiSnapshotStateCodec.decode(payload, config.limits)
                val transfer = state.transfer
                if (transfer != null) {
                    transfer.validateReplay(
                        target,
                        bindings[transfer.operation.nameInWasi],
                        state.descriptors,
                        config.limits,
                    )
                }
                val restore = process.descriptors.prepareRestore(state.descriptors, hooks)
                return HostSnapshotRestore {
                    restore.commit()
                    if (transfer != null) process.vectorIo.restore(transfer, target)
                }
            }
        }

    /** Names implemented by this host module. */
    public val supportedImports: Set<String> get() = WasiProcess.operations.keys.toSet()

    /**
     * End this process and release its files, including files installed by restore.
     * Call from the owner's finally block after the invocation has returned. To
     * abandon a restored continuation, cancel its store first. The embedder
     * retains ownership of standard streams, preopens and the store.
     *
     * Terminal and idempotent even when a file fails to close. All files get an
     * attempt. Later failures are suppressed on the first failure.
     */
    public suspend fun close() {
        val current = process ?: return
        requireNotBinding()
        owner?.store?.requireHostShutdownAllowed()
        process = null
        owner = null
        bindings.clear()
        // Keep the original exception and its suppressed failures across the context switch.
        withContext(NonCancellable) { current.descriptors.closeAll() }?.let { throw it }
    }

    private fun requireOpen(): WasiProcess =
        process ?: throw SnapshotStateException("WASI process is closed")

    /** Bind memory and descriptor state to one caller for the process lifetime. */
    public fun attach(instance: Instance) {
        if (owner === instance) return
        requireUnbound()
        if (instance.memories.isEmpty()) throw LinkException("WASI requires guest memory 0")
        // Registration may reject a conflicting participant. Publish the binding only on success.
        instance.store.registerHostSnapshotParticipant(instance, snapshotParticipant)
        owner = instance
    }

    private fun requireNotBinding() {
        if (binding) throw SnapshotStateException("WASI process is being attached")
    }

    private fun requireUnbound() {
        requireOpen()
        requireNotBinding()
        if (owner != null) {
            throw SnapshotStateException("one WasiPreview1 process cannot be attached to multiple instances")
        }
    }

    private fun requireAttachedInstance(instance: Instance) {
        if (owner !== instance) throw SnapshotStateException("WASI process is not attached to the calling instance")
    }

    internal suspend fun call(operation: WasiOperation, arguments: List<Value>): List<Value> {
        val process = requireOpen()
        val instance = checkNotNull(owner)
        check(!instance.store.hasRestoredExecution) { "resume the pending call before another WASI operation" }
        return operation.call(process, instance.memories.first(), arguments)
    }

    /** Bind only the requested operations. The signature table is shared by all processes. */
    public fun hostImport(name: String): HostImport {
        requireOpen()
        val operation = WasiProcess.operations[name]
            ?: throw LinkException("unsupported WASI Preview 1 import '$name'", WASI_SNAPSHOT_PREVIEW1, name)
        return bindings.getOrPut(name) {
            HostImport(operation.type, CallerAwareHostFunction { context, arguments ->
                requireAttachedInstance(context.caller)
                call(operation, arguments)
            })
        }
    }

    /**
     * Resolve the function imports of a module containing only WASI function
     * imports. The result preserves WebAssembly function-index order.
     */
    public fun resolve(module: Module): ResolvedImports {
        requireOpen()
        val resolved = mutableListOf<HostImport>()
        module.imports.forEach { import ->
            val function = import.desc as? ImportDesc.Function
                ?: throw LinkException(
                    "WASI resolver cannot provide a non-function import",
                    import.module,
                    import.field,
                )
            if (import.module != WASI_SNAPSHOT_PREVIEW1) {
                throw LinkException(
                    "no provider configured for this import module",
                    import.module,
                    import.field,
                )
            }
            val host = hostImport(import.field)
            val requiredType = module.types[function.typeIndex]
            if (host.type != requiredType) {
                throw LinkException(
                    "type mismatch: guest requires $requiredType but WASI defines ${host.type}",
                    import.module,
                    import.field,
                )
            }
            resolved += host
        }
        return ResolvedImports(functions = resolved)
    }

    /**
     * Instantiate a module, resolve its WASI imports, then attach memory zero.
     * The start function is deliberately not run automatically.
     */
    public fun instantiate(
        store: Store,
        module: Module,
    ): Instance {
        requireUnbound()
        val imports = resolve(module)
        // The Preview 1 resolver supplies only functions. Check for local memory
        // before initializers can allocate guest objects or register the instance.
        if (module.memories.isEmpty()) throw LinkException("WASI requires guest memory 0")
        if (store.hostSnapshotParticipant(snapshotParticipant.id) != null) {
            throw SnapshotStateException("store-wide state already owns the WASI descriptor id")
        }
        binding = true
        try {
            val guest = Instance.instantiateWithHostState(store, module, imports, snapshotParticipant)
            owner = guest
            return guest
        } finally {
            binding = false
        }
    }
}
