package io.heapy.kwasm

import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.StructType

/** Policy used when an enabled fuel counter cannot pay for the next instruction. */
@ExperimentalKwasmApi
public enum class FuelExhaustionPolicy {
    Trap,
    Suspend,
}

/**
 * Optional instruction-cost override. The default cost is one for every
 * instruction.
 *
 * A cost table selects the scalar interpreter path. The default uses the
 * checkpoint countdown to meter a slice of unit-cost instructions.
 */
@ExperimentalKwasmApi
public fun interface InstructionCostTable {
    public fun cost(instruction: Instr): Long
}

/**
 * Selects whether cooperative checkpoint code participates in execution.
 *
 * [CompiledOutEquivalent] exists only to measure the `SUSP-5` cost. It
 * inlines the IR loop without the per-instruction checkpoint
 * countdown and suppresses call-entry and loop-back-edge checkpoints. It
 * therefore disables cancellation observation, pausing, snapshots, and fuel;
 * embedders must never use it for untrusted or production guests.
 */
@ExperimentalKwasmApi
public enum class CheckpointMode {
    Enabled,

    @io.heapy.kwasm.InternalKwasmApi
    CompiledOutEquivalent,
}

/** Guest-owned execution ceilings. */
@ExperimentalKwasmApi
public data class ExecutionLimits(
    public val maxFrames: Int = 65_536,
    /** Operand slots in an invocation or a constant expression during initialization. */
    public val maxValueStackSlots: Int = 1_048_576,
    /** Maximum length of one guest GC array, measured in elements regardless of storage type. */
    public val maxGcArrayElements: Int = 10_000_000,
    /** Live parameters and declared locals across all guest frames, separate from the operand stack. */
    public val maxLocalStackSlots: Int = 1_048_576,
    /** Store-wide reachable WasmGC data and exception budget in logical bytes. */
    public val maxGcHeapBytes: Long = Long.MAX_VALUE,
    /** Store-wide logical size of distinct linear memories, including imports. */
    public val maxMemoryBytes: Long = Long.MAX_VALUE,
    /** Store-wide count of live table slots, including imports. */
    public val maxTableElements: Long = Long.MAX_VALUE,
) {
    init {
        require(maxFrames > 0) { "maxFrames must be positive" }
        require(maxValueStackSlots > 0) { "maxValueStackSlots must be positive" }
        require(maxLocalStackSlots >= 0) { "maxLocalStackSlots must be non-negative" }
        require(maxMemoryBytes >= 0) { "maxMemoryBytes must be non-negative" }
        require(maxTableElements >= 0) { "maxTableElements must be non-negative" }
        require(maxGcHeapBytes >= 0) { "maxGcHeapBytes must be non-negative" }
        require(maxGcArrayElements >= 0) { "maxGcArrayElements must be non-negative" }
    }
}

internal fun ExecutionLimits.ensureValueLimit(size: Int, additional: Int = 0) {
    if (additional > maxValueStackSlots - size) {
        throw ExecutionTrap(
            TrapKind.STACK_EXHAUSTED,
            "value stack has ${size.toLong() + additional} slots, maximum is $maxValueStackSlots",
        )
    }
}

/** Wasm lengths are unsigned even when the operand was an i32 with its high bit set. */
internal fun ExecutionLimits.checkedArrayLength(length: Int): Int {
    if (length.toUInt() > maxGcArrayElements.toUInt()) {
        throw ExecutionTrap(
            TrapKind.ARRAY_TOO_LARGE,
            "array length ${length.toUInt()} exceeds the per-array limit $maxGcArrayElements",
        )
    }
    return length
}

/** Store-level execution configuration. */
@ExperimentalKwasmApi
public data class StoreConfig(
    public val limits: ExecutionLimits = ExecutionLimits(),
    public val checkpointInterval: Int = 16_384,
    public val checkpointMode: CheckpointMode = CheckpointMode.Enabled,
    /** Choose canonical arithmetic NaNs while preserving exact guest and host bit patterns on copies. */
    public val canonicalizeNaNs: Boolean = false,
    public val fuelEnabled: Boolean = false,
    public val initialFuel: Long = 0,
    public val fuelExhaustionPolicy: FuelExhaustionPolicy = FuelExhaustionPolicy.Trap,
    public val instructionCosts: InstructionCostTable? = null,
    public val listener: ExecutionListener? = null,
    /** Store-wide host policy, including all instance-local result tables. */
    public val maxPendingHostResults: Int = Int.MAX_VALUE,
    /** Raw result payload bytes retained by host adapters until consumed or cancelled. */
    public val maxPendingHostBytes: Long = Long.MAX_VALUE,
) {
    init {
        require(checkpointInterval > 0) { "checkpointInterval must be positive" }
        require(maxPendingHostResults >= 0) { "maxPendingHostResults must be non-negative" }
        require(maxPendingHostBytes >= 0) { "maxPendingHostBytes must be non-negative" }
        require(initialFuel >= 0) { "initialFuel must not be negative" }
        require(checkpointMode == CheckpointMode.Enabled || !fuelEnabled) {
            "fuel requires checkpointMode=Enabled"
        }
    }
}

/** Dispatch a single source instruction at a time with the normal, portable fuel countdown. */
@InternalKwasmApi
public object StepInterpreter : ExecutionListener

/**
 * Allocation callbacks run after the new value reaches its operand stack, including in
 * constant expressions. Snapshot restoration and incoming host values are excluded.
 */
@ExperimentalKwasmApi
public interface ExecutionListener {
    public fun onArrayAllocated(type: ArrayType, length: Int) {}
    public fun onStructAllocated(type: StructType) {}
    public fun onCallStarted(instance: Instance, functionIndex: Int, arguments: List<Value>) {}
    /** The next source PC in the active body. A root host import has no guest frame. */
    public fun onCheckpoint(store: Store, functionIndex: Int?, instructionIndex: Int?) {}
    public fun onCallFinished(instance: Instance, functionIndex: Int, results: List<Value>) {}
    public fun onTrap(instance: Instance, trap: WasmTrap) {}
}
