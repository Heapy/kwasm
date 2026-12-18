package io.heapy.kwasm

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Instr

private const val MAX_REUSABLE_FRAMES: Int = 256
private const val MAX_REUSABLE_CONTROLS: Int = 1_024
private const val MAX_POOLED_CONTROL_SLOTS = 64

/** The canonical guest stack, shared by dispatch, side exits, heap tracing and snapshot restore. */
internal class ExecutionStack(private val limits: ExecutionLimits, private val code: ExecutionCode) {
    val values = RuntimeValueStack()
    val locals = RuntimeValueStack()
    val frames = RuntimeObjectStack<GuestCallFrame>()
    private val reusableFrames = RuntimeObjectStack<GuestCallFrame>()
    private val reusableControls = RuntimeObjectStack<GuestControlFrame>()

    fun ensureCallCapacity(parameters: Int, declaredLocals: Int) {
        if (frames.size >= limits.maxFrames) {
            throw ExecutionTrap(
                TrapKind.CALL_STACK_EXHAUSTED,
                "frame count ${frames.size.toLong() + 1} exceeds ${limits.maxFrames}",
            )
        }
        val slots = locals.size.toLong() + parameters + declaredLocals
        if (slots > limits.maxLocalStackSlots) {
            throw ExecutionTrap(
                TrapKind.CALL_STACK_EXHAUSTED,
                "local stack needs $slots slots; maximum is ${limits.maxLocalStackSlots}",
            )
        }
    }

    fun ensureValueLimit() {
        if (values.size > limits.maxValueStackSlots) {
            stackExhausted(values.size.toLong())
        }
    }

    fun ensureHostResultCapacity(count: Int) {
        if (count > limits.maxValueStackSlots - values.size) {
            stackExhausted(values.size.toLong() + count)
        }
    }

    private fun stackExhausted(size: Long): Nothing = throw ExecutionTrap(
        TrapKind.STACK_EXHAUSTED,
        "value stack has $size slots; maximum is ${limits.maxValueStackSlots}",
    )

    fun acquireControl(
        kind: ControlKind,
        body: List<Instr>,
        pc: Int,
        stackBase: Int,
        parameterCount: Int,
        resultCount: Int,
        labelArity: Int,
        exceptionHandler: GuestExceptionHandler? = null,
        caughtException: GuestException? = null,
    ): GuestControlFrame {
        val bodyPlan = code.planFor(body)
        val control = reusableControls.removeLastOrNull()
            ?: return GuestControlFrame(
                kind,
                body,
                pc,
                stackBase,
                parameterCount,
                resultCount,
                labelArity,
                exceptionHandler,
                caughtException,
                bodyPlan,
            )
        control.kind = kind
        control.body = body
        control.pc = pc
        control.stackBase = stackBase
        control.parameterCount = parameterCount
        control.resultCount = resultCount
        control.labelArity = labelArity
        control.exceptionHandler = exceptionHandler
        control.caughtException = caughtException
        control.bodyPlan = bodyPlan
        return control
    }

    fun releaseLastControl(frame: GuestCallFrame) {
        recycleControl(frame.controls.removeLast())
    }

    fun acquireFrame(
        instance: Instance,
        functionIndex: Int,
        functionName: String?,
        type: FuncType,
        localsBase: Int,
        localCount: Int,
        stackBase: Int,
        root: GuestControlFrame,
    ): GuestCallFrame {
        val frame = reusableFrames.removeLastOrNull()
            ?: return GuestCallFrame(
                instance,
                functionIndex,
                functionName,
                type,
                localsBase,
                localCount,
                stackBase,
                RuntimeObjectStack<GuestControlFrame>().also { it.addLast(root) },
            )
        frame.bind(instance, type)
        frame.functionIndex = functionIndex
        frame.functionName = functionName
        frame.localsBase = localsBase
        frame.localCount = localCount
        frame.stackBase = stackBase
        frame.controls.addLast(root)
        return frame
    }

    fun popFrame(): GuestCallFrame {
        val frame = frames.removeLast()
        locals.truncate(frame.localsBase)
        while (frame.controls.isNotEmpty()) {
            recycleControl(frame.controls.removeLast())
        }
        return frame
    }

    fun recycleFrame(frame: GuestCallFrame) {
        frame.unbind()
        if (reusableFrames.size < MAX_REUSABLE_FRAMES && frame.controls.capacity <= MAX_POOLED_CONTROL_SLOTS) {
            reusableFrames.addLast(frame)
        }
    }

    private fun recycleControl(control: GuestControlFrame) {
        if (reusableControls.size < MAX_REUSABLE_CONTROLS) {
            control.body = emptyList()
            control.exceptionHandler = null
            control.caughtException = null
            control.bodyPlan = EMPTY_BODY_PLAN
            reusableControls.addLast(control)
        }
    }

    fun clear() {
        while (frames.isNotEmpty()) recycleFrame(popFrame())
        values.clear()
        locals.clear()
    }

    fun visitReferences(trace: HeapTrace) {
        values.visitReferences(trace)
        locals.visitReferences(trace)
        for (i in 0 until frames.size) {
            val controls = frames[i].controls
            for (j in 0 until controls.size) trace.exception(controls[j].caughtException)
        }
    }

    fun trace(): List<GuestStackFrame> {
        val stack = ArrayList<GuestStackFrame>(frames.size)
        for (index in frames.lastIndex downTo 0) {
            val frame = frames[index]
            stack.add(
                GuestStackFrame(
                    frame.functionIndex,
                    frame.functionName,
                    frame.currentInstructionIndex,
                ),
            )
        }
        return stack
    }
}
