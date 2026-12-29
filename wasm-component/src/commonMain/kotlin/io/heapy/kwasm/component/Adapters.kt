package io.heapy.kwasm.component

import io.heapy.kwasm.Value

internal suspend inline fun <T> CallScope.use(block: () -> T): T {
    val result = try {
        block()
    } catch (failure: Throwable) {
        try {
            finish(success = false)
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
    finish(success = true)
    return result
}

internal suspend fun Activation.lower(def: Lower, values: List<Value>): List<Value> {
    if (!mayLeave) trap("cannot leave component during canonical transfer")
    val scope = CallScope(this)
    val abi = CanonicalABI(scope, def.options)
    val target = get(def.function) as ComponentFunction
    if (def.options.async) return asyncLower(def, values, abi, target)
    return scope.use {
        val args = abi.lift(def.type.arguments, values, 16) as List<*>
        scope.transfer()
        val value = target.call(args)
        val type = def.type.result
        val out = if (type.layout(def.options.pointer).flat.size > 1) values.last().bits() else null
        guarded { abi.lower(type, value, 1, out) }
    }
}

internal suspend fun Activation.builtin(op: Builtin, args: List<Value>): List<Value> {
    if (op.op in 2..4) return resourceOp(op, args.single().i32())
    return asyncBuiltin(op, args)
}
