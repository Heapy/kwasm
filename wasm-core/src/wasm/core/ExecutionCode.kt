package io.heapy.kwasm

import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.Fusion
import io.heapy.kwasm.ir.InlinePlan
import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.inlinePlan

/** Counts and primitive array payload sizes. All caches are local to one [Store]. */
@ExperimentalKwasmApi
public data class CodeCacheStats(
    public val plannedBodies: Int,
    public val overflowBodies: Int,
    public val fusionBytes: Int,
    public val irBodies: Int,
    public val irBytes: Int,
    public val registerCandidates: Int,
    public val registerPrograms: Int,
    public val registerCodeBytes: Int,
    public val registerSiteBytes: Int,
    public val registerScratchBytes: Int,
    /** Store budget reserved for kernel bindings. Excludes backend-owned code. */
    public val registerKernelBytes: Int,
    public val registerAccumulatorTransfers: Int,
    public val registerSuperinstructions: Int,
)

/** Store-local decisions. Ineligible bodies need no extra cache entries. */
internal class BodyPlan(val id: BodyId?, val ir: ExecutableBody?, val inlinePlan: InlinePlan? = null) {
    // A failed early-return guard can still leave a long suffix to interpret.
    val fusions: ByteArray? = if (ir == null || inlinePlan != null && inlinePlan.cost >= ir.size) null
    else Fusion.plan(ir, USE_TWO_SLOT_I32_EXPRESSION_PLAN)
    var checkedRegisters = false
    var registers: RegisterPlan? = null
    var profile: FunctionCounters? = null
}

internal class IrBudget(
    private val maxInstructions: Int,
    private val maxBodies: Int,
) {
    init {
        require(maxInstructions >= 0) { "maxInstructions must be non-negative" }
        require(maxBodies >= 0) { "maxBodies must be non-negative" }
    }

    var usedInstructions: Int = 0
        private set
    var usedBodies: Int = 0
        private set

    fun tryReserve(instructionCount: Int): Boolean {
        require(instructionCount >= 0) { "instructionCount must be non-negative" }
        if (usedBodies >= maxBodies) return false
        if (instructionCount > maxInstructions - usedInstructions) return false
        usedInstructions += instructionCount
        usedBodies++
        return true
    }
}

internal val EMPTY_BODY_PLAN: BodyPlan = BodyPlan(null, null)

/** Limit the source covered by plans, including bodies eligible only for specialization. */
internal const val MAX_PLAN_INSTRUCTIONS_PER_STORE: Int = 1_048_576
internal const val MAX_PLANNED_BODIES_PER_STORE: Int = 16_384
private const val PAGE_SIZE = 128

/**
 * One cache per store. The module supplies immutable body keys, never a cache slot.
 * Lookups cannot recurse into nested instruction lists or scan other functions.
 */
internal class ExecutionCode(
    private val maxInstructions: Int = MAX_PLAN_INSTRUCTIONS_PER_STORE,
    private val maxBodies: Int = MAX_PLANNED_BODIES_PER_STORE,
) {
    private val budget = IrBudget(
        maxInstructions = MAX_IR_INSTRUCTIONS_PER_STORE,
        maxBodies = MAX_IR_BODIES_PER_STORE,
    )
    val registers = RegisterSpecializer()
    var indexedAccess: ((Module, Int, List<Instr>) -> InlinePlan?)? = null
    val expressionScratch = IntArray(Fusion.MAX_DEPTH)

    // The usual single module needs one reference lookup per level and no hash entries.
    // Allocate only touched pages. Aliases at the same ordinal in other modules and sparse,
    // high ordinals use the identity map. A large source ordinal cannot size an allocation.
    private val pages = arrayOfNulls<Array<BodyPlan?>>(MAX_PLANNED_BODIES_PER_STORE / PAGE_SIZE)
    private var overflow: HashMap<BodyId, BodyPlan>? = null
    private var pageMask = Int.MAX_VALUE

    fun foldPages() {
        check(plannedBodies == 0 && pages.size.countOneBits() == 1)
        pageMask = pages.lastIndex
    }
    private var lastCode: BodyPlan = EMPTY_BODY_PLAN
    var plannedInstructions: Int = 0
        private set
    var fusionBytes: Int = 0
        private set
    var plannedBodies: Int = 0
        private set
    val irInstructions: Int get() = budget.usedInstructions
    val irBodies: Int get() = budget.usedBodies

    fun stats(): CodeCacheStats = CodeCacheStats(
        plannedBodies = plannedBodies,
        overflowBodies = overflow?.size ?: 0,
        fusionBytes = fusionBytes,
        irBodies = irBodies,
        irBytes = irInstructions * Long.SIZE_BYTES,
        registerCandidates = registers.attempts,
        registerPrograms = registers.programs,
        registerCodeBytes = registers.codeWords * Int.SIZE_BYTES,
        registerSiteBytes = registers.siteWords * Int.SIZE_BYTES,
        registerScratchBytes = registers.scratchWords * Int.SIZE_BYTES,
        registerKernelBytes = registers.kernelWords * Int.SIZE_BYTES,
        registerAccumulatorTransfers = registers.accumulatorTransfers,
        registerSuperinstructions = registers.superinstructions,
    )

    fun planFor(body: List<Instr>, module: Module? = null, function: Int = -1): BodyPlan {
        if (body.isEmpty()) return EMPTY_BODY_PLAN
        val id = (body as FrozenInstructions).id
        if (lastCode.id === id) return lastCode
        val page = (id.ordinal / PAGE_SIZE) and pageMask
        val slot = id.ordinal % PAGE_SIZE
        val entry = pages.getOrNull(page)?.get(slot)
        val cached = if (entry?.id === id) entry else overflow?.get(id)
        if (cached != null) {
            lastCode = cached
            return cached
        }
        if (plannedBodies >= maxBodies || body.size > maxInstructions - plannedInstructions) {
            return EMPTY_BODY_PLAN
        }
        val built = build(body, module, function)
        if (entry == null && page < pages.size) {
            val entries = pages[page] ?: arrayOfNulls<BodyPlan>(PAGE_SIZE).also { pages[page] = it }
            entries[slot] = built
        } else {
            val extra = overflow ?: HashMap<BodyId, BodyPlan>().also { overflow = it }
            extra[id] = built
        }
        plannedBodies++
        plannedInstructions += body.size
        fusionBytes += built.fusions?.size ?: 0
        lastCode = built
        return built
    }

    private fun build(body: FrozenInstructions, module: Module?, function: Int): BodyPlan {
        val ir = if (body.size <= MAX_IR_BODY_INSTRUCTIONS && budget.tryReserve(body.size)) ExecutableBody(body) else null
        val inline = ir?.inlinePlan(body, module)
            ?: if (ir != null && module != null) indexedAccess?.invoke(module, function, body) else null
        return BodyPlan(body.id, ir, inline)
    }
}

internal const val MAX_IR_BODY_INSTRUCTIONS: Int = 65_536
// LongArray payload: at most 512 KiB per body and 2 MiB per Store. The body
// limit also bounds the aggregate array-header overhead for tiny functions.
internal const val MAX_IR_INSTRUCTIONS_PER_STORE: Int = 262_144
internal const val MAX_IR_BODIES_PER_STORE: Int = 4_096
