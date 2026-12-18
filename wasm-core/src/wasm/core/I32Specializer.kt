package io.heapy.kwasm

import io.heapy.kwasm.ir.I32Plan
import io.heapy.kwasm.ir.planI32Body
import io.heapy.kwasm.ir.verifyStackMaps

private const val MAX_DEPTH = 128
internal const val MAX_I32_PLAN_WORDS_PER_STORE = 32 * 1024
private val EMPTY_SCRATCH = IntArray(0)

/**
 * The store executes one program at a time. Calls within it use numbered
 * scratch frames. All exits publish the live slots before another plan runs.
 */
internal class I32Specializer {
    var slots = EMPTY_SCRATCH
        private set
    var callers = EMPTY_SCRATCH
        private set
    var codeWords = 0
        private set
    val scratchWords: Int get() = slots.size + callers.size
    val usedWords: Int get() = codeWords + scratchWords
    var attempts: Int = 0
        private set
    var programs: Int = 0
        private set

    fun plan(frame: GuestCallFrame, control: GuestControlFrame): I32Plan? {
        val entry = control.bodyPlan
        if (entry === EMPTY_BODY_PLAN || entry.checkedI32) return entry.i32
        entry.checkedI32 = true
        if (usedWords >= MAX_I32_PLAN_WORDS_PER_STORE) return null
        attempts++
        val instance = frame.instance
        val plan = instance.module.planI32Body(
            frame.functionIndex, control.body, control.kind, entry.ir, USE_I32_BIT_EXTRACTION,
        ) ?: return null
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) plan.verifyStackMaps(instance.module, frame.functionIndex)
        if (!reserve(plan, instance.store.config.limits)) return null
        programs++
        entry.i32 = plan
        return plan
    }

    /** Charge the largest workspace once. Reject an over-budget plan before growing either buffer. */
    private fun reserve(plan: I32Plan, limits: ExecutionLimits): Boolean {
        val peak = plan.stride - plan.locals
        val depth = minOf(
            if (plan.recursive) MAX_DEPTH else 1,
            limits.maxFrames,
            limits.maxValueStackSlots / peak,
            if (plan.locals == 0) MAX_DEPTH else limits.maxLocalStackSlots / plan.locals,
        )
        if (depth == 0) return false
        val slotCount = maxOf(slots.size, plan.stride * depth)
        val callerCount = if (plan.recursive) maxOf(callers.size, depth) else callers.size
        if (codeWords + plan.code.size + slotCount + callerCount > MAX_I32_PLAN_WORDS_PER_STORE) return false
        if (slotCount > slots.size) slots = IntArray(slotCount)
        if (callerCount > callers.size) callers = IntArray(callerCount)
        codeWords += plan.code.size
        return true
    }
}
