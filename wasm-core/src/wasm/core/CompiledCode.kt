package io.heapy.kwasm

import io.heapy.kwasm.binary.Module

/** Change when the frame layout, source coordinate system or execution protocol changes. */
@InternalKwasmApi
public const val COMPILED_ABI: Int = 3

/** The portable Kotlin target uses no CPU-specific instructions. Other emitters name their exact target. */
@InternalKwasmApi
public data class CompilationSpec(
    public val backend: String = "kotlin",
    public val target: String = "common",
    public val cpuFeatures: String = "",
    public val canonicalizeNaNs: Boolean = false,
    public val relaxedSimd: Int = 0,
    public val options: String = "speed",
)

@InternalKwasmApi
public data class CompilationId(
    public val moduleSha256: String,
    public val abi: Int,
    public val spec: CompilationSpec,
)

@InternalKwasmApi
public fun Module.compilationId(spec: CompilationSpec): CompilationId =
    CompilationId(encodedSha256().toHexString(), COMPILED_ABI, spec)

/**
 * The PC is the next unpaid source instruction. The stack is relative to the region root
 * ('i' for i32, 'l' for i64, 'r' for a managed reference). Each parent contributes an instruction index (complement
 * for else) followed by the child control's operand base. No module objects cross stores.
 */
@InternalKwasmApi
public class CompiledPoint(
    public val body: Int,
    public val pc: Int,
    public val stack: String,
    public val parents: IntArray = intArrayOf(),
)

/** The guard-only variant measures target checks independently of call replacement. */
@InternalKwasmApi
public enum class ManagedCalls { Dispatch, Guard, Inline }

/** No heap roots, instance identities or type objects belong in a generated artifact. */
@InternalKwasmApi
public class ManagedLayout(
    public val locals: String,
    public val calls: ManagedCalls,
)

@InternalKwasmApi
public class CompiledLayout(
    public val function: Int,
    public val locals: Int,
    public val peak: Int,
    public val cost: Int,
    public val memory: Boolean,
    public val results: String,
    /** Entries are indexed by generated block number. The first is the region root. */
    public val entries: List<CompiledPoint>,
    /** Exit numbers start at one. Zero completes the region. */
    public val exits: List<CompiledPoint>,
    public val managed: ManagedLayout? = null,
    public val path: IntArray = intArrayOf(),
) {
    public val root: Int get() = entries.first().body
}

/**
 * Trusted host code. Read and spill [CompiledFrame.slots] in locals-then-operands order.
 * Return [CompiledFrame.leave] for every completed path, or [UNAVAILABLE] before any work.
 * A caller may be suspended only after this method has unwound.
 */
@InternalKwasmApi
public fun interface CompiledCode {
    public fun run(frame: CompiledFrame, block: Int): Int

    /** Permanent refusal. The store can discard all entries and accept a new request for this region. */
    public val retired: Boolean get() = false

    public companion object {
        public const val UNAVAILABLE: Int = -1
    }
}

@InternalKwasmApi
public class CompiledRegion(public val layout: CompiledLayout, public val code: CompiledCode)

@InternalKwasmApi
public class CompiledModule(public val id: CompilationId, public val regions: List<CompiledRegion>)

/** Counters cover committed source instructions. Calls and failed guards resume in the source dispatcher. */
@InternalKwasmApi
public data class CompiledStats(
    public val entries: Long,
    public val completions: Long,
    public val exits: Long,
    public val backedges: Long,
    public val instructions: Long,
    public val refused: Long,
    /** Only populated by an explicit profiling run. */
    public val managed: ManagedStats? = null,
    public val procedures: ProcedureStats? = null,
)
