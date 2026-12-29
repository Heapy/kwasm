package io.heapy.kwasm

import io.heapy.kwasm.binary.ControlKind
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
 * The execution a host participant is preparing to restore. The live [instance]
 * still has its original memory and registers until all participants have accepted.
 */
@ExperimentalKwasmApi
public class HostRestoreTarget internal constructor(execution: PreparedExecution) {
    public val instance: Instance = execution.instance
    private val pending = execution.pendingImport
    private val sizes = LongArray(instance.memories.size)

    init {
        val aliases = instance.imports.aliases.memories
        val memories = execution.snapshot.instance.memories
        var next = 0
        for (index in sizes.indices) {
            val first = aliases[index]
            sizes[index] = if (first == null) memories[next++].byteSize else sizes[first]
        }
    }

    /** The host call to replay, with a detached argument list, or null at a guest checkpoint. */
    public val pendingImport: PendingImport?
        get() = pending?.let { PendingImport(it.functionIndex, it.arguments()) }

    /** True when capturing or entering this exact restored call, even if a later call has the same arguments. */
    public val isImportPending: Boolean get() = pending != null && instance.store.isPendingImport(pending)

    /** Guest-visible size after commit, addressed by the module's memory index. */
    public fun memoryByteSize(index: Int): Long = sizes[index]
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

    /** Validate host state against [target] before committing any changes. */
    public fun prepareRestore(
        payload: ByteArray,
        target: HostRestoreTarget,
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
    private val contents: RuntimeMemorySnapshot,
) {
    public constructor(participantId: String, payload: ByteArray) :
        this(participantId, RuntimeMemorySnapshot(payload))

    public val size: Int get() = contents.size
    public fun payload(): ByteArray = contents.bytes()

    /** Copy directly to an encoded snapshot without exposing the participant's storage. */
    public fun copyInto(destination: ByteArray, destinationOffset: Int, from: Int = 0, length: Int = size - from) {
        contents.copyInto(destination, destinationOffset, from, length)
    }
}

/** [start] and the entire [expected] range were checked by the reader. */
internal expect fun snapshotRangeMatches(input: ByteArray, start: Int, expected: ByteArray): Boolean

/** A uniform nonzero run of full blocks or a raw block, shortened at the logical end. */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeMemoryRun(
    public val first: Long,
    public val count: Long,
    public val fill: Byte,
    public val data: RuntimeMemorySnapshot? = null,
) {
    init {
        require(first >= 0 && count > 0)
        if (data == null) require(fill != 0.toByte())
        else require(fill == 0.toByte() && count == 1L && data.runs == null && data.size in 1..MemoryInstance.STORAGE_BLOCK_BYTES)
    }
}

/**
 * Linear memory and data carried between the runtime and the snapshot codec.
 * Constructors detach mutable input and no getter exposes the backing storage.
 * Only [Store.restoreSnapshotBytes] can supply a view valid during that call.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeMemorySnapshot private constructor(
    private val owned: ByteArray?,
    private val input: RestoreInput?,
    private val start: Int,
    public val byteSize: Long,
    public val runs: List<RuntimeMemoryRun>? = null,
) {
    /** Byte count of a single contiguous payload, including passive data segments. */
    public val size: Int get() {
        check(runs == null) { "segmented memory has no contiguous payload" }
        return byteSize.toInt()
    }

    public constructor(bytes: ByteArray) : this(bytes, 0, bytes.size)

    public constructor(bytes: ByteArray, startIndex: Int, endIndex: Int) :
        this(bytes.copyOfRange(startIndex, endIndex), null, 0, (endIndex - startIndex).toLong())

    // Module data is immutable. A drop replaces the segment and never modifies its bytes.
    internal constructor(segment: DataSegment) : this(segment.rawInit, null, 0, segment.rawInit.size.toLong())

    internal class RestoreInput(private var source: ByteArray?) {
        val bytes: ByteArray get() = checkNotNull(source) { "snapshot restore input is closed" }

        fun read(start: Int, end: Int): RuntimeMemorySnapshot {
            require(start >= 0 && end >= start && end <= bytes.size)
            return RuntimeMemorySnapshot(null, this, start, (end - start).toLong())
        }

        fun close() {
            source = null
        }
    }

    public companion object {
        internal fun frozenBlock(data: ByteArray, length: Int): RuntimeMemorySnapshot =
            RuntimeMemorySnapshot(data, null, 0, length.toLong())

        /** Reject overlaps and hidden bytes beyond the current memory. */
        public fun segmented(byteSize: Long, runs: List<RuntimeMemoryRun>): RuntimeMemorySnapshot {
            require(byteSize > MemoryInstance.MAX_CONTIGUOUS_BYTES)
            val full = byteSize / MemoryInstance.STORAGE_BLOCK_BYTES
            val tail = (byteSize % MemoryInstance.STORAGE_BLOCK_BYTES).toInt()
            var end = 0L
            for (run in runs) {
                require(run.first >= end)
                if (run.first == full) require(tail > 0 && run.data?.size == tail)
                else {
                    require(run.count <= full - run.first)
                    require(run.data == null || run.data.size == MemoryInstance.STORAGE_BLOCK_BYTES)
                }
                end = run.first + run.count
            }
            return RuntimeMemorySnapshot(null, null, 0, byteSize, runs.frozen())
        }
    }

    private val contents: ByteArray get() = owned ?: checkNotNull(input).bytes

    internal fun matches(segment: DataSegment): Boolean {
        val original = segment.rawInit
        if (owned != null) return owned.contentEquals(original)
        if (original.size != size) return false
        return snapshotRangeMatches(contents, start, original)
    }

    public fun bytes(): ByteArray = contents.copyOfRange(start, start + size)

    /** Copy into a caller-owned buffer without exposing the captured bytes. */
    public fun copyInto(destination: ByteArray, destinationOffset: Int, from: Int = 0, length: Int = size - from) {
        require(from in 0..size && length in 0..size - from)
        contents.copyInto(destination, destinationOffset, start + from, start + from + length)
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimeTableSnapshot(values: List<Value.Ref>) {
    private val elements = values.frozen()
    private val needsOwner = elements.any { it.isDetachedFunction() }

    public val size: Int get() = elements.size
    public fun values(): List<Value.Ref> = elements
    internal fun values(owner: Instance): List<Value.Ref> =
        if (needsOwner) elements.map { it.bindSnapshotFunction(owner) as Value.Ref } else elements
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
    public val aliases: ImportAliases = ImportAliases.NONE,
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
    public val elementValues: Map<Int, RuntimeTableSnapshot> =
        if (elementValues.isEmpty()) emptyMap() else buildMap { putAll(elementValues) }

    public val memories: List<RuntimeMemorySnapshot> = memories.frozen()
    public val tables: List<RuntimeTableSnapshot> = tables.frozen()
    private val globalValues = SnapshotValues(globals)
    public val elementSegmentsDropped: List<Boolean> = elementSegmentsDropped.frozen()
    public val dataPayloads: List<RuntimeMemorySnapshot> = dataPayloads.frozen()

    public fun globals(): List<Value> = globalValues.read()
    internal fun globals(owner: Instance): List<Value> = globalValues.read(owner)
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
public class RuntimeControlSnapshot(
    public val kind: ControlKind,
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
    private val localValues = SnapshotValues(locals)
    public val controls: List<RuntimeControlSnapshot> = controls.frozen()

    public val localCount: Int get() = localValues.size
    public fun locals(): List<Value> = localValues.read()
    internal fun locals(owner: Instance): List<Value> = localValues.read(owner)
}

@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class RuntimePendingImportSnapshot(
    public val functionIndex: Int,
    arguments: List<Value>,
) {
    private val argumentValues = SnapshotValues(arguments)
    public fun arguments(): List<Value> = argumentValues.read()
    internal fun arguments(owner: Instance): List<Value> = argumentValues.read(owner)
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
    public val hostCall: RuntimeHostSnapshot? = null,
) {
    private val values = SnapshotValues(valueStack)
    public val frames: List<RuntimeFrameSnapshot> = frames.frozen()

    public fun valueStack(): List<Value> = values.read()
    internal fun valueStack(owner: Instance): List<Value> = values.read(owner)
}

/** A decoded function index belongs to the target instance. The null sentinel stays unowned. */
internal fun Value.bindSnapshotFunction(owner: Instance): Value =
    if (this is Value.Ref.Func && index >= 0 && this.owner == null) copy(owner = owner) else this

private fun Value.isDetachedFunction(): Boolean =
    this is Value.Ref.Func && index >= 0 && owner == null

/**
 * Numeric values and reference handles are immutable. The objects those
 * handles refer to retain their identity in the snapshot graph. Only vector
 * bytes must be isolated on both entry and read. Binding decoded functions
 * to a particular instance must also leave the stored values untouched.
 */
private class SnapshotValues(source: List<Value>) {
    private val values: List<Value>
    private val hasVectors: Boolean
    private val needsOwner: Boolean

    init {
        var vectors = false
        var detached = false
        values = if (source.isEmpty()) emptyList() else buildList(source.size) {
            for (value in source) {
                if (value is Value.V128) vectors = true
                if (value.isDetachedFunction()) detached = true
                add(value.copyVector())
            }
        }
        hasVectors = vectors
        needsOwner = detached
    }

    val size: Int get() = values.size

    fun read(owner: Instance? = null): List<Value> {
        if (!hasVectors && (owner == null || !needsOwner)) return values
        return values.map { value ->
            if (owner == null) value.copyVector() else value.copyVector().bindSnapshotFunction(owner)
        }
    }
}
