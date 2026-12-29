package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.ir.RegisterPlan
import io.heapy.kwasm.ir.VectorBinding
import io.heapy.kwasm.ir.VectorCompiler
import io.heapy.kwasm.ir.VectorKernel
import io.heapy.kwasm.ir.VectorKernelSpec
import io.heapy.kwasm.ir.VectorLoopCompiler
import io.heapy.kwasm.ir.VectorLoopKernel
import io.heapy.kwasm.ir.VectorLoopSpec
import io.heapy.kwasm.ir.planRegisterBody
import io.heapy.kwasm.ir.verifyStackMaps

private const val MAX_DEPTH = 128
internal const val MAX_REGISTER_PLAN_WORDS_PER_STORE = 32 * 1024
private val EMPTY_SCRATCH = IntArray(0)

/**
 * The store executes one program at a time. Calls within it use numbered
 * scratch frames. All exits publish the live slots before another plan runs.
 */
internal class RegisterSpecializer {
    var terminalExits = false
    var loopCompiler: ((GuestCallFrame, VectorLoopSpec) -> VectorLoopKernel?)? = null
    var vectorCompiler: ((GuestCallFrame, VectorKernelSpec) -> VectorKernel?)? = null
    var slots = EMPTY_SCRATCH
        private set
    var callers = EMPTY_SCRATCH
        private set
    var codeWords = 0
        private set
    var siteWords = 0
        private set
    val scratchWords: Int get() = slots.size + callers.size
    var kernelWords = 0
        private set
    val usedWords: Int get() = codeWords + siteWords + scratchWords + kernelWords
    var entries: Long = 0
    var exits: Long = 0
    var attempts: Int = 0
        private set
    var programs: Int = 0
        private set
    var accumulatorTransfers = 0
        private set
    var superinstructions = 0
        private set

    fun plan(frame: GuestCallFrame, control: GuestControlFrame, loopType: BlockType = BlockType.Empty): RegisterPlan? {
        val entry = control.bodyPlan
        if (entry.checkedRegisters) return entry.registers
        val counters = frame.instance.store.controller.signals.counters
        if (entry === EMPTY_BODY_PLAN) {
            counters?.reject(Rejection.Cache)
            return null
        }
        entry.checkedRegisters = true
        if (usedWords >= MAX_REGISTER_PLAN_WORDS_PER_STORE) {
            counters?.reject(Rejection.Cache)
            return null
        }
        attempts++
        val instance = frame.instance
        val plan = instance.module.planRegisterBody(
            frame.functionIndex, control.body, control.kind, entry.ir, USE_I32_BIT_EXTRACTION, loopType,
            accumulator = USE_REGISTER_ACCUMULATOR, superinstructions = USE_REGISTER_SUPERINSTRUCTIONS,
            canonicalizeNaNs = instance.store.config.canonicalizeNaNs,
            vectorFusion = USE_VECTOR_FUSION,
            terminalExits = terminalExits,
            vectorCompiler = vectorCompiler?.let { compile -> VectorCompiler { compile(frame, it) } },
            loopCompiler = loopCompiler?.let { compile -> VectorLoopCompiler { compile(frame, it) } },
        ) ?: run {
            counters?.reject(Rejection.Unsupported)
            return null
        }
        if (CHECK_VALIDATED_TYPED_STACK_TAGS) plan.verifyStackMaps(instance.module, frame.functionIndex)
        val rejection = reserve(plan, instance.store.config.limits)
        if (rejection != null) {
            counters?.reject(rejection)
            return null
        }
        programs++
        accumulatorTransfers += plan.accumulatorTransfers
        superinstructions += plan.superinstructions
        entry.registers = plan
        return plan
    }

    /** Charge the largest workspace once. Reject an over-budget plan before growing either buffer. */
    private fun reserve(plan: RegisterPlan, limits: ExecutionLimits): Rejection? {
        val depth = minOf(
            if (plan.recursive) MAX_DEPTH else 1,
            limits.maxFrames,
            limits.maxValueStackSlots / plan.peak,
            if (plan.locals == 0) MAX_DEPTH else limits.maxLocalStackSlots / plan.locals,
        )
        if (depth == 0) return Rejection.Depth
        val slotCount = maxOf(slots.size, plan.frameWords * depth)
        val callerCount = if (plan.recursive) maxOf(callers.size, depth) else callers.size
        val locations = plan.sites.size * (Long.SIZE_BYTES / Int.SIZE_BYTES)
        // Shape, operation and binding references. Compilers bound their own generated code caches.
        val kernels = kernelWords + (plan.kernels?.sumOf { if (it is VectorBinding.Loop) 24 else 14 } ?: 0)
        if (codeWords + siteWords + plan.code.size + locations + slotCount + callerCount + kernels >
            MAX_REGISTER_PLAN_WORDS_PER_STORE
        ) {
            return Rejection.Cache
        }
        if (slotCount > slots.size) slots = IntArray(slotCount)
        if (callerCount > callers.size) callers = IntArray(callerCount)
        kernelWords = kernels
        codeWords += plan.code.size
        siteWords += locations
        return null
    }
}
