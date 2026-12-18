package io.heapy.kwasm

import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.ir.ExecutableBody
import io.heapy.kwasm.ir.Fusion
import io.heapy.kwasm.ir.isIrCandidate

/** Counts and primitive array payload sizes. All caches are local to one [Store]. */
@ExperimentalKwasmApi
public data class CodeCacheStats(
    public val plannedBodies: Int,
    public val fusionBytes: Int,
    public val irBodies: Int,
    public val irBytes: Int,
    public val i32Candidates: Int,
    public val i32Programs: Int,
    public val i32ProgramAndScratchBytes: Int,
)

/** Store-local decisions. Ineligible bodies need no extra cache entries. */
internal class BodyPlan(val id: BodyId?, val ir: ExecutableBody?) {
    val fusions: ByteArray? = ir?.let { Fusion.plan(it, USE_TWO_SLOT_I32_EXPRESSION_PLAN) }
    var checkedI32 = false
    var i32: I32Program? = null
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
    val i32 = I32Specializer()
    val expressionScratch = IntArray(Fusion.MAX_DEPTH)

    // The usual single module needs one reference lookup per level and no hash entries.
    // Allocate only touched pages. Aliases at the same ordinal in other modules and sparse,
    // high ordinals use the identity map. A large source ordinal cannot size an allocation.
    private val pages = arrayOfNulls<Array<BodyPlan?>>(MAX_PLANNED_BODIES_PER_STORE / PAGE_SIZE)
    private var overflow: HashMap<BodyId, BodyPlan>? = null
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
        fusionBytes = fusionBytes,
        irBodies = irBodies,
        irBytes = irInstructions * Long.SIZE_BYTES,
        i32Candidates = i32.attempts,
        i32Programs = i32.programs,
        i32ProgramAndScratchBytes = i32.usedWords * Int.SIZE_BYTES,
    )

    fun planFor(body: List<Instr>): BodyPlan {
        if (body.isEmpty()) return EMPTY_BODY_PLAN
        val id = (body as FrozenInstructions).id
        if (lastCode.id === id) return lastCode
        val page = id.ordinal / PAGE_SIZE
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
        val built = build(body)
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

    private fun build(body: FrozenInstructions): BodyPlan {
        val ir = if (body.shouldLower() && budget.tryReserve(body.size)) ExecutableBody(body) else null
        return BodyPlan(body.id, ir)
    }
}

internal const val MAX_IR_BODY_INSTRUCTIONS: Int = 65_536
// LongArray payload: at most 512 KiB per body and 2 MiB per Store. The body
// limit also bounds the aggregate array-header overhead for tiny functions.
internal const val MAX_IR_INSTRUCTIONS_PER_STORE: Int = 262_144
internal const val MAX_IR_BODIES_PER_STORE: Int = 4_096
private const val IR_DENSITY_DENOMINATOR: Int = 8

private fun FrozenInstructions.shouldLower(): Boolean {
    if (size > MAX_IR_BODY_INSTRUCTIONS) return false
    var required = (size + IR_DENSITY_DENOMINATOR - 1) / IR_DENSITY_DENOMINATOR
    for (pc in indices) {
        if (this[pc].isIrCandidate() && --required == 0) return true
    }
    return false
}
