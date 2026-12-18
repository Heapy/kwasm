package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr

/** Each parent has already advanced past the instruction which installed the child. */
internal fun snapshotBodyStep(parent: GuestControlFrame, child: GuestControlFrame): RuntimeBodyStep {
    val index = parent.pc - 1
    val body = child.body
    fun invalid(): Nothing = throw SnapshotStateException("cannot locate active control at instruction $index")
    return when (val source = parent.body.getOrNull(index)) {
        is Instr.Block -> if (body === source.body) RuntimeBodyStep(index, RuntimeBodyBranch.Body) else invalid()
        is Instr.Loop -> if (body === source.body) RuntimeBodyStep(index, RuntimeBodyBranch.Body) else invalid()
        is Instr.TryTable -> if (body === source.body) RuntimeBodyStep(index, RuntimeBodyBranch.Body) else invalid()
        is Instr.If -> when {
            body === source.thenBody -> RuntimeBodyStep(index, RuntimeBodyBranch.Then)
            body === source.elseBody -> RuntimeBodyStep(index, RuntimeBodyBranch.Else)
            else -> invalid()
        }
        is Instr.LegacyTry -> when {
            body === source.body -> RuntimeBodyStep(index, RuntimeBodyBranch.Body)
            body === source.catchAll -> RuntimeBodyStep(index, RuntimeBodyBranch.CatchAll)
            else -> {
                val catch = source.catches.indexOfFirst { it.body === body }
                if (catch < 0) invalid()
                RuntimeBodyStep(index, RuntimeBodyBranch.Catch, catch)
            }
        }
        else -> invalid()
    }
}

private fun List<RuntimeBodyStep>.extendsPath(parent: List<RuntimeBodyStep>): Boolean {
    if (size != parent.size + 1) return false
    if (this is RuntimeBodyPathBuilder.Prefix && sharesRoute(parent)) return true
    return parent.indices.all { this[it] == parent[it] }
}

/**
 * Resolve the live path, control kinds and handlers before committing host state.
 * Typed stack maps check the stack bases and arities for the whole call path.
 */
internal fun prepareSnapshotControls(
    frame: RuntimeFrameSnapshot,
    frameIndex: Int,
    functionBody: List<Instr>,
    valueCount: Int,
): RuntimeObjectStack<GuestControlFrame> {
    if (frame.controls.isEmpty()) throw SnapshotStateException("frame $frameIndex has no control frames")
    val controls = RuntimeObjectStack<GuestControlFrame>(frame.controls.size)
    frame.controls.forEachIndexed { index, control ->
        fun invalid(message: String): Nothing =
            throw SnapshotStateException("frame $frameIndex control $index $message")

        val path = control.bodyPath
        val parent = controls.lastOrNull()
        val kind: ControlKind
        val body: List<Instr>
        var handler: GuestExceptionHandler? = null
        var inCatch = false
        if (parent == null) {
            if (path.isNotEmpty() || control.stackBase != frame.stackBase) invalid("has an invalid function root")
            kind = ControlKind.Function
            body = functionBody
        } else {
            if (!path.extendsPath(frame.controls[index - 1].bodyPath)) invalid("has an inconsistent parent path")
            val step = path.last()
            if (step.instructionIndex != parent.pc - 1) invalid("does not match the parent pc")
            if (step.branch != RuntimeBodyBranch.Catch && step.branchIndex != -1) invalid("has a branch index")
            val source = parent.body.getOrNull(step.instructionIndex) ?: invalid("has no source instruction")
            when (source) {
                is Instr.Block -> {
                    if (step.branch != RuntimeBodyBranch.Body) invalid("does not select a block body")
                    kind = ControlKind.Block
                    body = source.body
                }
                is Instr.Loop -> {
                    if (step.branch != RuntimeBodyBranch.Body) invalid("does not select a loop body")
                    kind = ControlKind.Loop
                    body = source.body
                }
                is Instr.If -> {
                    kind = ControlKind.If
                    body = when (step.branch) {
                        RuntimeBodyBranch.Then -> source.thenBody
                        RuntimeBodyBranch.Else -> source.elseBody
                        else -> invalid("does not select an if arm")
                    }
                }
                is Instr.TryTable -> {
                    if (step.branch != RuntimeBodyBranch.Body) invalid("does not select a try_table body")
                    kind = ControlKind.TryTable
                    body = source.body
                    handler = GuestExceptionHandler.Standard(source.catches)
                }
                is Instr.LegacyTry -> {
                    kind = ControlKind.LegacyTry
                    inCatch = step.branch != RuntimeBodyBranch.Body
                    body = when (step.branch) {
                        RuntimeBodyBranch.Body -> {
                            handler = GuestExceptionHandler.Legacy(source.catches, source.catchAll, source.delegateDepth)
                            source.body
                        }
                        RuntimeBodyBranch.Catch -> source.catches.getOrNull(step.branchIndex)?.body
                            ?: invalid("has an unknown legacy catch")
                        RuntimeBodyBranch.CatchAll -> source.catchAll ?: invalid("has no catch_all")
                        else -> invalid("does not select a legacy try arm")
                    }
                }
                else -> invalid("does not refer to a control instruction")
            }
        }
        if (control.kind != kind.toRuntimeKind()) invalid("kind disagrees with $kind")
        if (inCatch != (control.caughtException != null)) invalid("has inconsistent caught exception state")
        if (control.pc !in 0..body.size) invalid("pc ${control.pc} is outside 0..${body.size}")
        val base = parent?.stackBase ?: frame.stackBase
        if (control.stackBase !in base..valueCount) invalid("stack base ${control.stackBase} is outside $base..$valueCount")
        controls.addLast(
            GuestControlFrame(
                kind, body, control.pc, control.stackBase,
                control.parameterCount, control.resultCount, control.labelArity,
                exceptionHandler = handler,
                caughtException = control.caughtException,
            ),
        )
    }
    return controls
}

internal fun ExecutionStack.snapshotFrames(instance: Instance): List<RuntimeFrameSnapshot> {
    val frameSnapshots = ArrayList<RuntimeFrameSnapshot>(frames.size)
    for (frameIndex in 0 until frames.size) {
        val frame = frames[frameIndex]
        if (frame.instance !== instance) {
            throw SnapshotStateException("the suspended frame stack spans an instance not being snapshotted")
        }
        val function = instance.module.functions.getOrNull(
            frame.functionIndex - instance.imports.functions.size,
        ) ?: throw SnapshotStateException(
            "frame function ${frame.functionIndex} is not a local function in the snapshotted instance",
        )
        val controlSnapshots = ArrayList<RuntimeControlSnapshot>(frame.controls.size)
        val route = RuntimeBodyPathBuilder()
        for (controlIndex in 0 until frame.controls.size) {
            val control = frame.controls[controlIndex]
            controlSnapshots.add(
                RuntimeControlSnapshot(
                    kind = control.kind.toRuntimeKind(),
                    bodyPath = if (controlIndex == 0) {
                        if (function.body !== control.body) {
                            throw SnapshotStateException("unknown root body in function ${frame.functionIndex}")
                        }
                        emptyList()
                    } else {
                        route.append(snapshotBodyStep(frame.controls[controlIndex - 1], control))
                    },
                    pc = control.pc,
                    stackBase = control.stackBase,
                    parameterCount = control.parameterCount,
                    resultCount = control.resultCount,
                    labelArity = control.labelArity,
                    caughtException = control.caughtException,
                ),
            )
        }
        frameSnapshots.add(
            RuntimeFrameSnapshot(
                functionIndex = frame.functionIndex,
                locals = locals.toList(frame.localsBase, frame.localCount),
                stackBase = frame.stackBase,
                controls = controlSnapshots,
            ),
        )
    }
    return frameSnapshots
}

internal fun ControlKind.toRuntimeKind(): RuntimeControlKind = when (this) {
    ControlKind.Function -> RuntimeControlKind.Function
    ControlKind.Block -> RuntimeControlKind.Block
    ControlKind.Loop -> RuntimeControlKind.Loop
    ControlKind.If -> RuntimeControlKind.If
    ControlKind.TryTable -> RuntimeControlKind.TryTable
    ControlKind.LegacyTry -> RuntimeControlKind.LegacyTry
}
