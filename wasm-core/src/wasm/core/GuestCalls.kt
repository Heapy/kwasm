package io.heapy.kwasm

/** A null argument list transfers the validated suffix of the guest stack into locals. */
internal fun Instance.pushGuestCall(
    functionIndex: Int,
    arguments: List<Value>? = null,
    tail: Boolean = false,
) {
    val index = functionIndex - module.importedFunctionCount
    val function = module.localFunctions[index]
    val type = module.localFunctions.type(index)
    val parameters = type.params.size
    val results = type.results.size
    val declared = function.locals.size
    val stack = store.stack
    val base = if (tail) {
        stack.releaseLastFrame()
    } else {
        stack.values.size - if (arguments == null) parameters else 0
    }

    stack.ensureCallCapacity(parameters, declared)
    val localsBase = stack.locals.size
    if (arguments == null) {
        stack.values.moveTopTo(stack.locals, parameters)
    } else {
        for (argument in arguments) stack.locals.addLast(argument)
    }
    if (tail) stack.values.truncate(base)
    if (declared != 0) stack.locals.appendZeroLocals(functionIndex, function.locals, module)

    val root = stack.acquireControl(
        kind = ControlKind.Function,
        body = function.body,
        pc = 0,
        stackBase = base,
        parameterCount = 0,
        resultCount = results,
        labelArity = results,
    )
    val frame = stack.acquireFrame(
        instance = this,
        functionIndex = functionIndex,
        type = type,
        localsBase = localsBase,
        localCount = parameters + declared,
        stackBase = base,
        root = root,
    )
    stack.frames.addLast(frame)
    store.config.listener?.onCallStarted(this, functionIndex, stack.locals.toList(localsBase, parameters))
}
