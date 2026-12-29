package io.heapy.kwasm

import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.VectorLoopSpec

/** Host observations only. An exit counts once even when the VM replays a branch. */
@InternalKwasmApi
@ConsistentCopyVisibility
public data class ExecutionProfile internal constructor(
    public val functions: Long,
    public val backedges: Long,
    public val registerEntries: Long,
    public val interpreterExits: Long,
    public val operations: Long,
    public val loops: Long,
    public val iterations: Long,
    public val vectorBytes: Long,
    public val kernelInstructions: Long,
    public val rangeChecks: Long,
    public val rejections: Map<Rejection, Long>,
)

@InternalKwasmApi
public enum class Rejection {
    Unsupported, Cache, Cost, Depth, Storage, Fuel, Interval, Observed, Globals, Range, Arithmetic, Signal,
}

@InternalKwasmApi
public data class FunctionProfile(public val entries: Long, public val backedges: Long)

internal class FunctionCounters {
    var entries = 0L
    var backedges = 0L
}

internal class ExecutionCounters(val traceVectorMemory: Boolean, val regions: RegionCounters? = null) {
    // Include empty and inlined bodies without creating execution plans or retaining modules.
    private val byBody = mutableMapOf<BodyId, FunctionCounters>()
    private val overflow = FunctionCounters()

    fun select(body: List<Instr>, plan: BodyPlan? = null): FunctionCounters {
        plan?.profile?.let { return it }
        val id = plan?.id ?: (body as FrozenInstructions).id
        val counts = byBody[id] ?: if (byBody.size >= MAX_PLANNED_BODIES_PER_STORE) {
            overflow
        } else {
            FunctionCounters().also { byBody[id] = it }
        }
        // The empty plan is shared by every store. All other plans are store-local.
        if (plan?.id != null) plan.profile = counts
        return counts
    }

    fun owner(frame: GuestCallFrame): FunctionCounters {
        val root = frame.controls[0]
        return select(root.body, root.bodyPlan)
    }

    fun function(module: Module, index: Int): FunctionProfile? {
        val body = module.localFunctions.getOrNull(index - module.importedFunctionCount)?.body ?: return null
        val counts = byBody[(body as FrozenInstructions).id] ?: return null
        return FunctionProfile(counts.entries, counts.backedges)
    }

    var operations = 0L
    var loops = 0L
    var iterations = 0L
    var vectorBytes = 0L
    var kernelInstructions = 0L
    var rangeChecks = 0L
    private val rejected = LongArray(Rejection.entries.size)

    fun reject(reason: Rejection) {
        rejected[reason.ordinal]++
    }

    fun rejectShortSlice(store: Store, required: Int) {
        reject(if (store.config.fuelEnabled && store.meter.fuel <= required) Rejection.Fuel else Rejection.Interval)
    }

    fun snapshot(registers: RegisterSpecializer) = ExecutionProfile(
        overflow.entries + byBody.values.sumOf { it.entries },
        overflow.backedges + byBody.values.sumOf { it.backedges },
        registers.entries, registers.exits, operations, loops, iterations, vectorBytes, kernelInstructions, rangeChecks,
        Rejection.entries.filter { rejected[it.ordinal] != 0L }.associateWith { rejected[it.ordinal] },
    )
}

/** Called while planning. Use observations from a completed run or a different, parked store. */
@InternalKwasmApi
public fun interface TierEstimator {
    public fun estimate(module: Module, functionIndex: Int, spec: VectorLoopSpec): TierEstimate
}

/** Host estimate per binding. Ties stay on the VM. Division avoids overflowing a lifetime saving. */
@InternalKwasmApi
public data class TierEstimate(
    public val remainingCalls: Long,
    public val savingNs: Long,
    public val preparationNs: Long,
    public val cacheBytes: Int,
) {
    init {
        require(remainingCalls >= 0 && preparationNs >= 0 && cacheBytes >= 0)
    }

    internal fun reject(availableBytes: Int): Rejection? = when {
        cacheBytes > availableBytes -> Rejection.Cache
        savingNs <= 0 || remainingCalls <= preparationNs / savingNs -> Rejection.Cost
        else -> null
    }
}
