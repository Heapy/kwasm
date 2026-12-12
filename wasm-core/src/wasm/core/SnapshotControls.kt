package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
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
 * Resolve the live path once, before committing host state. The serialized
 * control kind, arities and handler must agree with the source instruction.
 */
internal fun Instance.prepareSnapshotControls(
    frame: RuntimeFrameSnapshot,
    frameIndex: Int,
    functionBody: List<Instr>,
    results: Int,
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
        val blockType: BlockType?
        var handler: GuestExceptionHandler? = null
        var inCatch = false
        if (parent == null) {
            if (path.isNotEmpty() || control.stackBase != frame.stackBase) invalid("has an invalid function root")
            kind = ControlKind.Function
            body = functionBody
            blockType = null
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
                    blockType = source.blockType
                    body = source.body
                }
                is Instr.Loop -> {
                    if (step.branch != RuntimeBodyBranch.Body) invalid("does not select a loop body")
                    kind = ControlKind.Loop
                    blockType = source.blockType
                    body = source.body
                }
                is Instr.If -> {
                    kind = ControlKind.If
                    blockType = source.blockType
                    body = when (step.branch) {
                        RuntimeBodyBranch.Then -> source.thenBody
                        RuntimeBodyBranch.Else -> source.elseBody
                        else -> invalid("does not select an if arm")
                    }
                }
                is Instr.TryTable -> {
                    if (step.branch != RuntimeBodyBranch.Body) invalid("does not select a try_table body")
                    kind = ControlKind.TryTable
                    blockType = source.blockType
                    body = source.body
                    handler = GuestExceptionHandler.Standard(source.catches)
                }
                is Instr.LegacyTry -> {
                    kind = ControlKind.LegacyTry
                    blockType = source.blockType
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
        val signature = (blockType as? BlockType.TypeIndex)?.let { module.functionTypeByTypeIndex(it.index) }
        val parameters = signature?.params?.size ?: 0
        val returns = when (blockType) {
            null -> results
            BlockType.Empty -> 0
            is BlockType.Single -> 1
            is BlockType.TypeIndex -> checkNotNull(signature).results.size
        }
        val label = if (kind == ControlKind.Loop) parameters else returns
        if (control.parameterCount != parameters || control.resultCount != returns || control.labelArity != label) {
            invalid("has arities inconsistent with its block signature")
        }
        controls.addLast(
            GuestControlFrame(
                kind, body, control.pc, control.stackBase, parameters, returns, label,
                exceptionHandler = handler,
                caughtException = control.caughtException,
                linearHotCode = store.linearHotCode(body),
            ),
        )
    }
    return controls
}
