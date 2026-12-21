package io.heapy.kwasm

/** Fully bound before host callbacks, still separate from the live store and its code cache. */
internal class PreparedExecution(
    val instance: Instance,
    val snapshot: RuntimeStoreSnapshot,
    val pendingImport: RuntimePendingImportSnapshot?,
    private val stack: ExecutionStack,
    private val storage: PreparedStorage,
) {
    /** Failed preparations must not consume the target's planning budget. */
    fun install(): ExecutionStack {
        val code = instance.store.code
        for (index in 0 until stack.frames.size) {
            val frame = stack.frames[index]
            val controls = frame.controls
            for (depth in 0 until controls.size) {
                val control = controls[depth]
                control.bodyPlan = code.planFor(control.body, if (depth == 0) frame.instance.module else null)
            }
        }
        storage.install()
        return stack
    }
}

internal class BoundFrame(val guest: GuestCallFrame, val locals: List<Value>)

internal enum class SnapshotPart { Single, Member, Stack }

internal fun prepareExecution(
    instance: Instance,
    snapshot: RuntimeStoreSnapshot,
    freshInstance: Boolean,
    part: SnapshotPart = SnapshotPart.Single,
): PreparedExecution {
    val store = instance.store
    val config = store.config
    instance.imports.aliases.requireMatch(snapshot.instance.aliases)
    store.storage.validateRestore(instance, snapshot.instance)
    instance.rebindAndValidateSnapshotGraph(snapshot)
    store.gcHeap.validateRestore(instance, snapshot)
    if (snapshot.fuel < 0) {
        throw SnapshotStateException("fuel is negative")
    }
    if (
        snapshot.instructionsUntilCheckpoint < 0 ||
        snapshot.instructionsUntilCheckpoint > config.checkpointInterval
    ) {
        throw SnapshotStateException(
            "checkpoint countdown ${snapshot.instructionsUntilCheckpoint} is outside " +
                "0..${config.checkpointInterval}",
        )
    }
    if (snapshot.hostCall != null && snapshot.frames.isEmpty() && snapshot.pendingImport == null) {
        throw SnapshotStateException("a host call needs a suspended guest dispatch")
    }
    val values = snapshot.valueStack(instance)
    if (values.size > config.limits.maxValueStackSlots) {
        throw SnapshotStateException(
            "value stack has ${values.size} slots; limit is ${config.limits.maxValueStackSlots}",
        )
    }
    values.forEachIndexed { index, value ->
        instance.validateSnapshotValue(value) { "value stack slot $index" }
    }
    if (snapshot.frames.size > config.limits.maxFrames) {
        throw SnapshotStateException(
            "frame stack has ${snapshot.frames.size} frames; limit is ${config.limits.maxFrames}",
        )
    }
    val frames = ArrayList<BoundFrame>(snapshot.frames.size)
    var remainingLocals = config.limits.maxLocalStackSlots
    snapshot.frames.forEachIndexed { frameIndex, frame ->
        if (frame.localCount > remainingLocals) {
            throw SnapshotStateException("local stack exceeds limit ${config.limits.maxLocalStackSlots}")
        }
        val base = config.limits.maxLocalStackSlots - remainingLocals
        remainingLocals -= frame.localCount
        val localFunctionIndex = frame.functionIndex - instance.imports.functions.size
        val function = instance.module.functions.getOrNull(localFunctionIndex)
            ?: throw SnapshotStateException(
                "frame $frameIndex refers to non-local function ${frame.functionIndex}",
            )
        if (frame.stackBase !in 0..values.size) {
            throw SnapshotStateException(
                "frame $frameIndex stack base ${frame.stackBase} is outside 0..${values.size}",
            )
        }
        val controls = prepareSnapshotControls(frame, frameIndex, function.body, values.size)
        val guest = GuestCallFrame(
            instance = instance,
            functionIndex = frame.functionIndex,
            type = instance.functionType(frame.functionIndex),
            localsBase = base,
            localCount = frame.localCount,
            stackBase = frame.stackBase,
            controls = controls,
        )
        frames += BoundFrame(guest, frame.locals(instance))
    }
    val pendingImport = snapshot.pendingImport?.let { pending ->
        if (pending.functionIndex !in instance.imports.functions.indices) {
            throw SnapshotStateException(
                "pending import function ${pending.functionIndex} is not an imported function",
            )
        }
        if (instance.guestTarget(pending.functionIndex) != null) {
            throw SnapshotStateException("pending import function ${pending.functionIndex} is a guest alias")
        }
        val arguments = pending.arguments(instance)
        val type = instance.functionType(pending.functionIndex)
        if (arguments.size != type.params.size) {
            throw SnapshotStateException(
                "pending import has ${arguments.size} arguments; expected ${type.params.size}",
            )
        }
        arguments.forEachIndexed { index, value ->
            if (!value.matches(type.params[index], instance.module)) {
                throw SnapshotStateException(
                    "pending import argument $index has ${value.valueType()}, expected ${type.params[index]}",
                )
            }
            instance.validateSnapshotValue(value) { "pending import argument $index" }
        }
        RuntimePendingImportSnapshot(pending.functionIndex, arguments)
    }
    instance.validateSnapshotOperands(frames, values, pendingImport)
    val storage = when (part) {
        SnapshotPart.Single -> instance.prepareSnapshotStorage(snapshot.instance, freshInstance)
        SnapshotPart.Member -> instance.prepareSnapshotStorage(snapshot.instance, freshInstance, local = true)
        SnapshotPart.Stack -> {
            with(snapshot.instance) {
                if (memories.isNotEmpty() || tables.isNotEmpty() || globals().isNotEmpty() ||
                    elementSegmentsDropped.isNotEmpty() || dataPayloads.isNotEmpty() || elementValues.isNotEmpty()
                ) throw SnapshotStateException("a detached stack cannot contain storage")
            }
            PreparedStorage {}
        }
    }

    val stack = ExecutionStack(config.limits, store.code)
    stack.values.reserve(values.size)
    stack.locals.reserve(config.limits.maxLocalStackSlots - remainingLocals)
    values.forEach(stack.values::addLast)
    for (frame in frames) {
        frame.locals.forEach(stack.locals::addLast)
        stack.frames.addLast(frame.guest)
    }
    return PreparedExecution(instance, snapshot, pendingImport, stack, storage)
}
