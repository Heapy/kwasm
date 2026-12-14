package io.heapy.kwasm

import io.heapy.kwasm.binary.DataSegment
import io.heapy.kwasm.binary.frozen

/**
 * Marker implemented by snapshot-codec hooks that can also serve optional
 * host-state participants registered with a [Store].
 *
 * Each participant defines a more specific sub-interface for the resources it
 * owns. Keeping this marker in `:core` lets host modules participate without
 * depending on the optional snapshot codec.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public interface HostSnapshotHooks

/**
 * Host-owned mutable state that must travel with a runtime snapshot.
 *
 * [capture] returns an opaque, deterministic payload owned by this
 * participant. [prepareRestore] must parse and validate the complete payload,
 * resolve every host resource through [hooks], and return a commit whose
 * execution is non-failing and does not suspend.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public interface HostSnapshotParticipant {
    /** Stable, globally unique identifier stored in the snapshot. */
    public val id: String

    /** Capture this participant while its owning store is suspended. */
    public fun capture(hooks: HostSnapshotHooks?): ByteArray

    /**
     * Prepare restoration without mutating live host state.
     *
     * Returning normally promises that [HostSnapshotRestore.commit] is a
     * non-failing map/state swap. A participant must fail here when hooks or
     * rehydrated resources are unavailable.
     */
    public fun prepareRestore(
        payload: ByteArray,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore
}

/**
 * Host-owned state whose portable representation is bound to one [Instance].
 *
 * A store can own multiple instances. Implement this interface when a
 * participant must distinguish state belonging to the instance being
 * snapshotted from state belonging to another instance in the same store.
 * Snapshot codecs call these overloads with the exact source or target
 * instance; the context-free [HostSnapshotParticipant] methods deliberately
 * fail so callers cannot accidentally erase that ownership boundary.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public interface InstanceScopedHostSnapshotParticipant : HostSnapshotParticipant {
    /** Capture state owned by [instance]. */
    public fun capture(
        instance: Instance,
        hooks: HostSnapshotHooks?,
    ): ByteArray

    /** Prepare state that will be owned by [instance] after restoration. */
    public fun prepareRestore(
        payload: ByteArray,
        instance: Instance,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore

    override fun capture(hooks: HostSnapshotHooks?): ByteArray =
        throw SnapshotStateException(
            "host snapshot participant '$id' requires an instance-scoped capture",
        )

    override fun prepareRestore(
        payload: ByteArray,
        hooks: HostSnapshotHooks?,
    ): HostSnapshotRestore =
        throw SnapshotStateException(
            "host snapshot participant '$id' requires an instance-scoped restore",
        )
}

/**
 * A fully validated host-state restoration ready for an infallible commit.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public fun interface HostSnapshotRestore {
    public fun commit()
}

/** Immutable opaque host-participant state carried by `:snapshot`. */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeHostSnapshot(
    public val participantId: String,
    payload: ByteArray,
) {
    private val bytes: ByteArray = payload.copyOf()

    public val size: Int get() = bytes.size
    public fun payload(): ByteArray = bytes.copyOf()
}

/**
 * Immutable bridge between the runtime and the optional `:snapshot` codec.
 *
 * These objects describe runtime state only; they deliberately do not define a
 * wire format. Mutable input is copied on entry and no getter exposes the
 * backing storage. Immutable snapshots can safely be shared across layers.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeMemorySnapshot {
    private val contents: ByteArray

    public constructor(bytes: ByteArray) : this(bytes, 0, bytes.size)

    public constructor(bytes: ByteArray, startIndex: Int, endIndex: Int) {
        contents = bytes.copyOfRange(startIndex, endIndex)
    }

    // Module data is immutable. A drop replaces the segment and never modifies its bytes.
    internal constructor(segment: DataSegment) {
        contents = segment.rawInit
    }

    internal fun matches(segment: DataSegment): Boolean = contents.contentEquals(segment.rawInit)

    public val size: Int get() = contents.size
    public fun bytes(): ByteArray = contents.copyOf()

    /** Copy into a caller-owned buffer without exposing the captured bytes. */
    public fun copyInto(destination: ByteArray, destinationOffset: Int) {
        contents.copyInto(destination, destinationOffset)
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeTableSnapshot(values: List<Value.Ref>) {
    private val elements: List<Value.Ref> = values.map { copySnapshotValue(it) as Value.Ref }

    public val size: Int get() = elements.size
    public fun values(): List<Value.Ref> = elements.map { copySnapshotValue(it) as Value.Ref }
    internal fun values(owner: Instance): List<Value.Ref> = elements.map { copySnapshotValue(it, owner) as Value.Ref }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeInstanceSnapshot(
    memories: List<RuntimeMemorySnapshot>,
    tables: List<RuntimeTableSnapshot>,
    globals: List<Value>,
    elementSegmentsDropped: List<Boolean>,
    dataPayloads: Collection<RuntimeMemorySnapshot>,
    elementValues: Map<Int, RuntimeTableSnapshot>,
) {
    public constructor(
        memories: List<RuntimeMemorySnapshot>,
        tables: List<RuntimeTableSnapshot>,
        globals: List<Value>,
        elementSegmentsDropped: List<Boolean>,
        dataSegments: List<ByteArray>,
        elementValues: Map<Int, RuntimeTableSnapshot>,
    ) : this(
        memories, tables, globals, elementSegmentsDropped,
        dataSegments.map { RuntimeMemorySnapshot(it) }, elementValues,
    )

    public constructor(
        memories: List<RuntimeMemorySnapshot>,
        tables: List<RuntimeTableSnapshot>,
        globals: List<Value>,
        elementSegmentsDropped: List<Boolean>,
        dataSegments: List<ByteArray>,
    ) : this(memories, tables, globals, elementSegmentsDropped, dataSegments, emptyMap())

    /** Live passive segments whose values cannot be reconstructed from simple ref.func / ref.null entries. */
    public val elementValues: Map<Int, RuntimeTableSnapshot> = elementValues.toMap()

    public val memories: List<RuntimeMemorySnapshot> =
        memories.toList()
    public val tables: List<RuntimeTableSnapshot> =
        tables.map { RuntimeTableSnapshot(it.values()) }
    private val globalValues: List<Value> = globals.map(::copySnapshotValue)
    public val elementSegmentsDropped: List<Boolean> = elementSegmentsDropped.toList()
    public val dataPayloads: List<RuntimeMemorySnapshot> = dataPayloads.frozen()

    public fun globals(): List<Value> = globalValues.map(::copySnapshotValue)
    internal fun globals(owner: Instance): List<Value> = globalValues.map { copySnapshotValue(it, owner) }
    public fun dataSegments(): List<ByteArray> = dataPayloads.map { it.bytes() }
}

/** A stable route from a function body to one nested structured-control body. */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public data class RuntimeBodyStep(
    public val instructionIndex: Int,
    public val branch: RuntimeBodyBranch,
    public val branchIndex: Int = -1,
)

/**
 * The body paths of successive active controls in a call frame are prefixes
 * of one route. Append once per control. Each returned list retains its
 * original length and cannot be mutated, even as the route grows.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeBodyPathBuilder {
    private val steps = ArrayList<RuntimeBodyStep>()

    public fun append(step: RuntimeBodyStep): List<RuntimeBodyStep> {
        steps.add(step)
        return Prefix(steps, steps.size)
    }

    internal class Prefix(
        private val steps: List<RuntimeBodyStep>,
        override val size: Int,
    ) : AbstractList<RuntimeBodyStep>() {
        override fun get(index: Int): RuntimeBodyStep {
            if (index !in indices) throw IndexOutOfBoundsException("body path index $index outside 0 until $size")
            return steps[index]
        }

        fun sharesRoute(other: List<RuntimeBodyStep>): Boolean = other is Prefix && other.steps === steps
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public enum class RuntimeBodyBranch {
    Body,
    Then,
    Else,
    Catch,
    CatchAll,
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public enum class RuntimeControlKind {
    Function,
    Block,
    Loop,
    If,
    TryTable,
    LegacyTry,
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeControlSnapshot(
    public val kind: RuntimeControlKind,
    bodyPath: List<RuntimeBodyStep>,
    public val pc: Int,
    public val stackBase: Int,
    public val parameterCount: Int,
    public val resultCount: Int,
    public val labelArity: Int,
    /** Legacy-EH exception retained by this control for `rethrow`. */
    public val caughtException: GuestException? = null,
) {
    public val bodyPath: List<RuntimeBodyStep> =
        if (bodyPath is RuntimeBodyPathBuilder.Prefix) bodyPath else bodyPath.frozen()
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeFrameSnapshot(
    public val functionIndex: Int,
    locals: List<Value>,
    public val stackBase: Int,
    controls: List<RuntimeControlSnapshot>,
) {
    private val localValues: List<Value> = locals.map(::copySnapshotValue)
    public val controls: List<RuntimeControlSnapshot> = controls.frozen()

    public val localCount: Int get() = localValues.size
    public fun locals(): List<Value> = localValues.map(::copySnapshotValue)
    internal fun locals(owner: Instance): List<Value> = localValues.map { copySnapshotValue(it, owner) }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimePendingImportSnapshot(
    public val functionIndex: Int,
    arguments: List<Value>,
) {
    private val argumentValues: List<Value> = arguments.map(::copySnapshotValue)
    public fun arguments(): List<Value> = argumentValues.map(::copySnapshotValue)
    internal fun arguments(owner: Instance): List<Value> = argumentValues.map { copySnapshotValue(it, owner) }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeStoreSnapshot(
    public val instance: RuntimeInstanceSnapshot,
    valueStack: List<Value>,
    frames: List<RuntimeFrameSnapshot>,
    public val pendingImport: RuntimePendingImportSnapshot?,
    public val fuel: Long,
    public val instructionsUntilCheckpoint: Int,
) {
    private val values: List<Value> = valueStack.map(::copySnapshotValue)
    public val frames: List<RuntimeFrameSnapshot> = frames.frozen()

    public fun valueStack(): List<Value> = values.map(::copySnapshotValue)
    internal fun valueStack(owner: Instance): List<Value> = values.map { copySnapshotValue(it, owner) }
}

/** A decoded function index belongs to the target instance. The null sentinel stays unowned. */
internal fun Value.bindSnapshotFunction(owner: Instance): Value =
    if (this is Value.Ref.Func && index >= 0 && this.owner == null) copy(owner = owner) else this

internal fun copySnapshotValue(value: Value): Value = copySnapshotValue(value, null)

private fun copySnapshotValue(value: Value, owner: Instance?): Value = when (value) {
    is Value.I32 -> value.copy()
    is Value.I64 -> value.copy()
    is Value.F32 -> value.copy()
    is Value.F64 -> value.copy()
    is Value.V128 -> Value.V128(value.bytes.copyOf())
    is Value.Ref.Func -> if (owner == null) value.copy() else value.bindSnapshotFunction(owner)
    is Value.Ref.Extern -> value.copy()
    is Value.Ref.Host -> Value.Ref.Host(value.value)
    is Value.Ref.I31 -> value.copy()
    is Value.Ref.Gc -> value.copy()
    is Value.Ref.Exn -> value.copy()
    is Value.Ref.AnyExtern -> value.copy()
}
