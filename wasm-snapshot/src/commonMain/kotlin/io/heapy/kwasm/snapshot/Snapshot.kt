package io.heapy.kwasm.snapshot

import io.heapy.kwasm.CheckpointMode
import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.Instance
import io.heapy.kwasm.ResolvedImports
import io.heapy.kwasm.RuntimeHostSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotModuleMismatch
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.Store
import io.heapy.kwasm.WASM_RUNTIME_VERSION
import io.heapy.kwasm.binary.Module

/** Allocation and structural ceilings applied before decoding untrusted bytes. */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class SnapshotLimits(
    public val maxSnapshotBytes: Long = 1L shl 30,
    public val maxSectionBytes: Long = 1L shl 30,
    public val maxSections: Int = 64,
    public val maxMemories: Int = 1_000,
    public val maxMemoryRuns: Int = 1_000_000,
    public val maxTotalMemoryBytes: Long = 1L shl 32,
    public val maxTables: Int = 1_000,
    public val maxTableElements: Int = 10_000_000,
    public val maxGlobals: Int = 1_000_000,
    public val maxValues: Int = 1_048_576,
    public val maxFrames: Int = 65_536,
    public val maxControlsPerFrame: Int = 65_536,
    public val maxLocalsPerFrame: Int = 1_000_000,
    public val maxBodyPathDepth: Int = 65_536,
    public val maxSegments: Int = 1_000_000,
    public val maxBlobBytes: Int = 256 * 1024 * 1024,
    public val maxExternKeyBytes: Int = 1 * 1024 * 1024,
    public val maxHostParticipants: Int = 64,
    public val maxHostParticipantIdBytes: Int = 1024,
    public val maxHostParticipantStateBytes: Int = 64 * 1024 * 1024,
    public val maxRuntimeVersionBytes: Int = 256,
    public val maxHeapObjects: Int = 1_000_000,
    public val maxHeapValues: Int = 10_000_000,
    public val maxReferenceNesting: Int = 256,
) {
    init {
        require(maxSnapshotBytes > 0)
        require(maxSectionBytes > 0)
        require(maxSections in 1..65_535)
        require(maxMemories >= 0)
        require(maxMemoryRuns >= 0)
        require(maxTotalMemoryBytes >= 0)
        require(maxTables >= 0)
        require(maxTableElements >= 0)
        require(maxGlobals >= 0)
        require(maxValues >= 0)
        require(maxFrames >= 0)
        require(maxControlsPerFrame >= 0)
        require(maxLocalsPerFrame >= 0)
        require(maxBodyPathDepth >= 0)
        require(maxSegments >= 0)
        require(maxHeapObjects >= 0)
        require(maxHeapValues >= 0)
        require(maxReferenceNesting >= 0)
        require(maxBlobBytes >= 0)
        require(maxExternKeyBytes >= 0)
        require(maxHostParticipants >= 0)
        require(maxHostParticipantIdBytes > 0)
        require(maxHostParticipantStateBytes >= 0)
        require(maxRuntimeVersionBytes > 0)
    }
}

/**
 * Converts opaque host references to portable keys and back.
 *
 * Returning `null` declines a reference. Snapshotting/restoration then fails
 * with a diagnostic naming every unresolved reference encountered.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public interface SnapshotHooks : HostSnapshotHooks {
    public fun externalizeExternRef(handle: Int): ByteArray?
    public fun rehydrateExternRef(key: ByteArray): Int?

    /**
     * Externalize an arbitrary non-null host object carried by `externref`.
     *
     * The default preserves compatibility for hosts that historically wrapped
     * integer handles in [io.heapy.kwasm.Value.Ref.Host].
     */
    public fun externalizeHostExternRef(value: Any): ByteArray? =
        (value as? Int)?.let(::externalizeExternRef)

    /**
     * Rehydrate a host object. Returning `null` declines the key and causes
     * restoration to fail before the target instance is mutated.
     */
    public fun rehydrateHostExternRef(key: ByteArray): Any? =
        rehydrateExternRef(key)
}

/**
 * A stable, seekable snapshot, such as a file written with [KwasmSnapshot.captureTo].
 * [readAt] fills up to length bytes starting at the requested position. Return the number
 * read, or zero at EOF. Reads may occur out of order. Never retain the supplied buffer or
 * change the source or target store during restoration.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class SnapshotSource private constructor(
    public val size: Long,
    internal val array: ByteArray?,
    internal val readAt: ((Long, ByteArray, Int, Int) -> Int)?,
) {
    public constructor(
        size: Long,
        readAt: (position: Long, buffer: ByteArray, offset: Int, length: Int) -> Int,
    ) : this(size, null, readAt)

    internal constructor(bytes: ByteArray) : this(bytes.size.toLong(), bytes, null)

    init {
        require(size >= 0)
    }
}

/** Header fields available without decoding the state sections. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class SnapshotHeader internal constructor(
    public val formatVersion: Int,
    public val runtimeVersion: String,
    public val featureFlags: ULong,
    moduleHash: ByteArray,
    public val sectionCount: Int,
) {
    private val hash: ByteArray = moduleHash.copyOf()
    public fun moduleHash(): ByteArray = hash.copyOf()
}

/** Versioned portable snapshot encoder and restorer. */
@io.heapy.kwasm.ExperimentalKwasmApi
public object KwasmSnapshot {
    public const val FORMAT_VERSION: Int = 6

    /**
     * Capture [instance] at a defined suspension point.
     *
     * Snapshot mode requires canonical NaNs. Custom instruction-cost functions
     * are rejected because their semantics cannot be represented portably.
     * Host-state participants registered with the store are captured through
     * [hooks] in the same transaction.
     */
    public fun capture(
        instance: Instance,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): ByteArray = capture(instance, hooks, limits, null)

    /**
     * Write one complete snapshot starting at [offset] and return the number of bytes written.
     * The caller owns [destination] and must keep it exclusively available during the call.
     * Bytes outside the written range remain unchanged, including any suffix from a longer snapshot.
     *
     * The same suspension and configuration rules as [capture] apply. The encoder checks the
     * available space and [limits] before writing to [destination]. A short buffer raises
     * [SnapshotStateException]. Host callbacks may already have run if a size depends on them.
     */
    public fun captureInto(
        instance: Instance,
        destination: ByteArray,
        offset: Int = 0,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): Int {
        require(offset in 0..destination.size) { "offset is outside the destination" }
        val capacity = destination.size - offset
        if (capacity == 0) throw SnapshotStateException("no space for a snapshot in the destination")
        val bounded = if (capacity < limits.maxSnapshotBytes) limits.copy(maxSnapshotBytes = capacity.toLong()) else limits
        val output = SnapshotBinary.Destination(destination, offset)
        capture(instance, hooks, bounded, output)
        return output.written.toInt()
    }

    /**
     * Write the same bytes as [capture] in chunks of at most 64 KiB. Consume each slice
     * synchronously without retaining or modifying it or mutating the store during capture.
     * The encoder checks limits before the first write.
     * A failing sink can leave a partial stream. Publish it only after this call returns.
     */
    public fun captureTo(
        instance: Instance,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
        write: (bytes: ByteArray, offset: Int, length: Int) -> Unit,
    ): Long {
        val output = SnapshotBinary.Destination(write = write)
        capture(instance, hooks, limits, output)
        return output.written
    }

    /** Record fixed-width cell offsets in a regular snapshot for a statically compiled integer guest. */
    @io.heapy.kwasm.InternalKwasmApi
    public fun captureIntegerImage(
        instance: Instance,
        memories: IntArray,
        globals: IntArray,
    ): ByteArray {
        require(instance.module.imports.isEmpty() && memories.size == instance.memories.size &&
            globals.size == instance.globals.size)
        return capture(instance, null, SnapshotLimits(), null, SnapshotBinary.ImageOffsets(memories, globals))
    }

    private fun capture(
        instance: Instance,
        hooks: SnapshotHooks?,
        limits: SnapshotLimits,
        output: SnapshotBinary.Destination?,
        image: SnapshotBinary.ImageOffsets? = null,
    ): ByteArray {
        val store = instance.store
        requireSnapshotConfiguration(store)
        return store.encodeSnapshotState(
            instance,
            hooks,
            beforeCopy = { SnapshotBinary.checkInstanceLimits(instance, limits) },
            idleImage = image != null,
        ) { state, directMemories ->
            SnapshotBinary.encode(
                instance, store, state, hooks, limits, directMemories = directMemories, destination = output, image = image,
            )
        }
    }

    /** Decode only the bounded header and section directory metadata. */
    public fun inspect(
        bytes: ByteArray,
        limits: SnapshotLimits = SnapshotLimits(),
    ): SnapshotHeader = inspect(SnapshotSource(bytes), limits)

    /** Read the header and check section bounds without loading the complete snapshot. */
    public fun inspect(
        source: SnapshotSource,
        limits: SnapshotLimits = SnapshotLimits(),
    ): SnapshotHeader = SnapshotBinary.inspect(source, limits)

    /**
     * Restore into an already-created instance. Keep [bytes] unchanged during this call.
     *
     * The runtime version, module hash and store configuration are checked
     * before copying memory or asking [hooks] to rehydrate external references.
     * Later validation can still fail after a hook has run.
     */
    public fun restore(
        bytes: ByteArray,
        instance: Instance,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): Instance = restore(SnapshotSource(bytes), instance, hooks, limits)

    /** Restore an existing instance from a seekable source without a contiguous input array. */
    public fun restore(
        source: SnapshotSource,
        instance: Instance,
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): Instance {
        requireSnapshotConfiguration(instance.store)
        return instance.store.restoreSnapshotBytes(source.array, hooks) { readMemory ->
            val decoded = SnapshotBinary.decode(
                source, hooks, limits, readMemory, instance.module, instance.imports.aliases,
                instance.store.snapshotStorageAllowance(instance),
            ) { header, config, _ ->
                verifyCompatibility(header, config, instance.module, instance.store)
            }
            instance.store.restoreSnapshotState(
                instance = instance,
                snapshot = decoded.state,
                hostSnapshots = decoded.hostStates,
                hooks = hooks,
            )
            instance
        }
    }

    /**
     * Link [module] with [imports] and install the captured state directly,
     * skipping guest initializers. Keep [bytes] unchanged during this call.
     *
     * Imported memories and tables require the existing-instance overload.
     * Host modules such as WASI that register snapshot participants during instance attachment also
     * require the existing-instance overload so the target participant exists
     * before restoration is prepared. This overload rejects snapshots with
     * host-participant state before rehydrating external references.
     */
    public fun restore(
        bytes: ByteArray,
        module: Module,
        store: Store,
        imports: ResolvedImports = ResolvedImports(),
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): Instance = restore(SnapshotSource(bytes), module, store, imports, hooks, limits)

    /** Restore private storage directly. The same import rules apply as for the byte-array overload. */
    public fun restore(
        source: SnapshotSource,
        module: Module,
        store: Store,
        imports: ResolvedImports = ResolvedImports(),
        hooks: SnapshotHooks? = null,
        limits: SnapshotLimits = SnapshotLimits(),
    ): Instance {
        requireSnapshotConfiguration(store)
        return store.restoreSnapshotBytes(source.array, hooks) { readMemory ->
            val decoded = SnapshotBinary.decode(
                source, hooks, limits, readMemory, module, imports.aliases,
                store.snapshotStorageAllowance(null),
            ) { header, config, hostCount ->
                verifyCompatibility(header, config, module, store)
                if (hostCount != 0) {
                    throw SnapshotStateException(
                        "snapshot contains host-participant state; instantiate and attach host " +
                            "modules, then use the existing-instance restore overload",
                    )
                }
            }
            store.instantiateAndRestoreSnapshot(
                module = module,
                imports = imports,
                snapshot = decoded.state,
            )
        }
    }

    internal fun requireSnapshotConfiguration(store: Store) {
        if (store.config.checkpointMode != CheckpointMode.Enabled) {
            throw SnapshotStateException(
                "checkpointMode=Enabled is required for snapshots",
            )
        }
        if (!store.config.canonicalizeNaNs) {
            throw SnapshotStateException(
                "canonicalizeNaNs=true is required for portable snapshots",
            )
        }
        if (store.config.instructionCosts != null) {
            throw SnapshotStateException(
                "custom instruction costs have no portable snapshot identity",
            )
        }
    }

    internal fun verifyCompatibility(
        header: SnapshotHeader,
        stored: SnapshotConfiguration,
        module: Module,
        store: Store,
    ) {
        if (header.runtimeVersion != WASM_RUNTIME_VERSION) {
            throw SnapshotFormatException(
                "snapshot runtime ${header.runtimeVersion} is incompatible with " +
                    "runtime $WASM_RUNTIME_VERSION",
            )
        }
        val actualHash = module.encodedSha256()
        val expectedHash = header.moduleHash()
        if (!expectedHash.contentEquals(actualHash)) {
            throw SnapshotModuleMismatch(expectedHash, actualHash)
        }
        val actual = store.config
        if (
            stored.limits != actual.limits ||
            stored.checkpointInterval != actual.checkpointInterval ||
            stored.fuelEnabled != actual.fuelEnabled ||
            stored.fuelExhaustionPolicy != actual.fuelExhaustionPolicy
        ) {
            throw SnapshotStateException(
                "store configuration differs from snapshot: " +
                    "limits/checkpoint/fuel policy must match exactly",
            )
        }
    }
}

internal data class SnapshotConfiguration(
    val limits: ExecutionLimits,
    val checkpointInterval: Int,
    val fuelEnabled: Boolean,
    val fuelExhaustionPolicy: FuelExhaustionPolicy,
)

internal data class DecodedSnapshot(
    val header: SnapshotHeader,
    val configuration: SnapshotConfiguration,
    val state: RuntimeStoreSnapshot,
    val hostStates: List<RuntimeHostSnapshot>,
)
