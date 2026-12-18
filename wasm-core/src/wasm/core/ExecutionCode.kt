package io.heapy.kwasm

import io.heapy.kwasm.binary.BodyId
import io.heapy.kwasm.binary.FrozenInstructions
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.ir.ExecutableBody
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
    var fusions: ByteArray? = null
        private set
    var checkedI32 = false
    var i32: I32Program? = null

    /** Most short functions have no fusion. Only materialize metadata on the first match. */
    fun fusionTable(size: Int): ByteArray = fusions ?: ByteArray(size).also { fusions = it }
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

/** Bound the byte-per-instruction plan separately from the optional IR words. */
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
    val expressionScratch = IntArray(MAX_LINEAR_I32_EXPRESSION_DEPTH)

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
        val plan = BodyPlan(body.id, ir)
        for (index in 0 until body.lastIndex) {
            val first = body[index]
            val second = body[index + 1]
            val third = body.getOrNull(index + 2)
            if (
                USE_TWO_SLOT_I32_EXPRESSION_PLAN &&
                hasPlannedTwoSlotI32Expression(body, index)
            ) {
                plan.fusionTable(body.size)[index] = LINEAR_PLAN_TWO_SLOT_I32_EXPRESSION_SET
                continue
            }
            val expressionLength = body.i32ExpressionLengthFrom(index)
            if (expressionLength >= MIN_LINEAR_I32_EXPRESSION_LENGTH) {
                plan.fusionTable(body.size)[index] = (LINEAR_PLAN_I32_EXPRESSION_OFFSET + expressionLength).toByte()
                continue
            }
            if (
                first is Instr.Simple &&
                first.opcode.isPlannedI32Binary() &&
                second is Instr.FcIndex &&
                second.opcode == 0x21
            ) {
                plan.fusionTable(body.size)[index] = LINEAR_PLAN_STACK_BINARY_SET
                continue
            }
            if (
                first is Instr.I32Const &&
                second is Instr.Simple &&
                second.opcode.isPlannedI32Binary()
            ) {
                plan.fusionTable(body.size)[index] =
                    if (third is Instr.FcIndex && third.opcode == 0x21) {
                        LINEAR_PLAN_CONST_BINARY_SET
                    } else {
                        LINEAR_PLAN_CONST_BINARY
                    }
                continue
            }
            if (first !is Instr.FcIndex || first.opcode != 0x20) continue
            if (
                second is Instr.Simple &&
                second.opcode.isPlannedI32Binary()
            ) {
                plan.fusionTable(body.size)[index] =
                    if (third is Instr.FcIndex && third.opcode == 0x21) {
                        LINEAR_PLAN_LOCAL_BINARY_SET
                    } else {
                        LINEAR_PLAN_LOCAL_BINARY
                    }
                continue
            }
            if (
                second is Instr.Load &&
                second.opcode.isPlannedI32Load()
            ) {
                if (
                    third is Instr.Load &&
                    third.opcode.isPlannedI32Load()
                ) {
                    val fourth = body.getOrNull(index + 3)
                    plan.fusionTable(body.size)[index] = when {
                        fourth is Instr.FcIndex && fourth.opcode == 0x21 ->
                            LINEAR_PLAN_LOCAL_I32_LOAD_LOAD_SET
                        fourth is Instr.FcIndex && fourth.opcode == 0x22 ->
                            LINEAR_PLAN_LOCAL_I32_LOAD_LOAD_TEE
                        else -> LINEAR_PLAN_LOCAL_I32_LOAD_LOAD
                    }
                } else {
                    plan.fusionTable(body.size)[index] = when {
                        third is Instr.FcIndex && third.opcode == 0x21 ->
                            LINEAR_PLAN_LOCAL_I32_LOAD_SET
                        third is Instr.FcIndex && third.opcode == 0x22 ->
                            LINEAR_PLAN_LOCAL_I32_LOAD_TEE
                        else -> LINEAR_PLAN_LOCAL_I32_LOAD
                    }
                }
                continue
            }
            if (
                second !is Instr.I32Const &&
                (second !is Instr.FcIndex || second.opcode != 0x20)
            ) {
                continue
            }
            val operation = third as? Instr.Simple ?: continue
            if (operation.opcode.isPlannedI32Binary()) {
                val fourth = body.getOrNull(index + 3)
                plan.fusionTable(body.size)[index] = when {
                    operation.opcode.isPlannedI32Comparison() && fourth is Instr.BrIf ->
                        LINEAR_PLAN_PRODUCERS_COMPARE_BR_IF
                    fourth is Instr.FcIndex && fourth.opcode == 0x21 ->
                        if (body.getOrNull(index + 4) is Instr.Br) {
                            LINEAR_PLAN_PRODUCERS_BINARY_SET_BR
                        } else {
                            LINEAR_PLAN_PRODUCERS_BINARY_SET
                        }
                    fourth is Instr.Simple && fourth.opcode.isPlannedI32Binary() -> {
                        val fifth = body.getOrNull(index + 4)
                        when {
                            fifth is Instr.FcIndex && fifth.opcode == 0x21 ->
                                LINEAR_PLAN_PRODUCERS_BINARY_BINARY_SET
                            fifth is Instr.Simple && fifth.opcode.isPlannedI32Binary() -> {
                                val sixth = body.getOrNull(index + 5)
                                if (sixth is Instr.FcIndex && sixth.opcode == 0x21) {
                                    LINEAR_PLAN_PRODUCERS_BINARY_BINARY_BINARY_SET
                                } else {
                                    LINEAR_PLAN_PRODUCERS_BINARY_BINARY_BINARY
                                }
                            }
                            else -> LINEAR_PLAN_PRODUCERS_BINARY_BINARY
                        }
                    }
                    else -> LINEAR_PLAN_PRODUCERS_BINARY
                }
            }
        }
        return plan
    }
}

internal const val MAX_IR_BODY_INSTRUCTIONS: Int = 65_536
// LongArray payload: at most 512 KiB per body and 2 MiB per Store. The body
// limit also bounds the aggregate array-header overhead for tiny functions.
internal const val MAX_IR_INSTRUCTIONS_PER_STORE: Int = 262_144
internal const val MAX_IR_BODIES_PER_STORE: Int = 4_096
private const val IR_DENSITY_DENOMINATOR: Int = 8

internal const val MAX_LINEAR_I32_EXPRESSION_DEPTH: Int = 8
internal const val LINEAR_PLAN_I32_EXPRESSION_OFFSET: Int = 16
private const val MIN_LINEAR_I32_EXPRESSION_LENGTH: Int = 6
private const val MAX_LINEAR_I32_EXPRESSION_LENGTH: Int =
    Byte.MAX_VALUE - LINEAR_PLAN_I32_EXPRESSION_OFFSET

internal const val LINEAR_PLAN_STACK_BINARY_SET: Byte = -2
internal const val LINEAR_PLAN_PRODUCERS_BINARY_SET: Byte = -4
internal const val LINEAR_PLAN_LOCAL_BINARY_SET: Byte = -5
internal const val LINEAR_PLAN_CONST_BINARY_SET: Byte = -6
internal const val LINEAR_PLAN_PRODUCERS_BINARY_BINARY_SET: Byte = -7
internal const val LINEAR_PLAN_PRODUCERS_BINARY_BINARY_BINARY_SET: Byte = -8
internal const val LINEAR_PLAN_LOCAL_I32_LOAD_SET: Byte = -9
internal const val LINEAR_PLAN_LOCAL_I32_LOAD_TEE: Byte = -10
internal const val LINEAR_PLAN_LOCAL_I32_LOAD_LOAD_SET: Byte = -11
internal const val LINEAR_PLAN_LOCAL_I32_LOAD_LOAD_TEE: Byte = -12
internal const val LINEAR_PLAN_PRODUCERS_COMPARE_BR_IF: Byte = -13
internal const val LINEAR_PLAN_PRODUCERS_BINARY_SET_BR: Byte = -14
internal const val LINEAR_PLAN_TWO_SLOT_I32_EXPRESSION_SET: Byte = -15
internal const val LINEAR_PLAN_CONST_BINARY: Byte = 2
internal const val LINEAR_PLAN_PRODUCERS_BINARY: Byte = 3
internal const val LINEAR_PLAN_PRODUCERS_BINARY_BINARY: Byte = 4
internal const val LINEAR_PLAN_LOCAL_BINARY: Byte = 5
internal const val LINEAR_PLAN_PRODUCERS_BINARY_BINARY_BINARY: Byte = 6
internal const val LINEAR_PLAN_LOCAL_I32_LOAD: Byte = 7
internal const val LINEAR_PLAN_LOCAL_I32_LOAD_LOAD: Byte = 8

private fun FrozenInstructions.shouldLower(): Boolean {
    if (size > MAX_IR_BODY_INSTRUCTIONS) return false
    var required = (size + IR_DENSITY_DENOMINATOR - 1) / IR_DENSITY_DENOMINATOR
    for (pc in indices) {
        if (this[pc].isIrCandidate() && --required == 0) return true
    }
    return false
}

private fun Int.isPlannedI32Binary(): Boolean =
    this in 0x46..0x4F || this in 0x6A..0x78

private fun Int.isPlannedI32Comparison(): Boolean = this in 0x46..0x4F

private fun Int.isPlannedI32Load(): Boolean =
    this == 0x28 || this in 0x2C..0x2F

private fun List<Instr>.i32ExpressionLengthFrom(start: Int): Int {
    var depth = 0
    val endExclusive =
        minOf(size, start + MAX_LINEAR_I32_EXPRESSION_LENGTH)
    for (index in start until endExclusive) {
        when (val instruction = this[index]) {
            is Instr.I32Const -> {
                if (depth == MAX_LINEAR_I32_EXPRESSION_DEPTH) return 0
                depth++
            }
            is Instr.FcIndex -> when (instruction.opcode) {
                0x20 -> {
                    if (depth == MAX_LINEAR_I32_EXPRESSION_DEPTH) return 0
                    depth++
                }
                0x21 -> {
                    if (depth != 1) return 0
                    return index - start + 1
                }
                else -> return 0
            }
            is Instr.Simple -> {
                if (!instruction.opcode.isPlannedI32Binary() || depth < 2) return 0
                depth--
            }
            else -> return 0
        }
    }
    return 0
}
