package io.heapy.kwasm.component

import io.heapy.kwasm.Value

internal suspend fun Activation.asyncLift(def: Lift, flat: List<Value>, scope: CallScope): Any? =
    trap("async lift requires the component scheduler")

internal suspend fun Activation.asyncLower(
    def: Lower, values: List<Value>, abi: CanonicalABI, target: ComponentFunction,
): List<Value> = trap("async lower requires the component scheduler")

internal suspend fun Activation.asyncBuiltin(op: Builtin, args: List<Value>): List<Value> =
    trap("unsupported canonical operation ${op.op}")

internal class ReaderHandle(val wire: Wire, value: ComponentResource) : Handle(value)

internal fun CallScope.liftChannel(t: Wire, index: Int): ComponentResource {
    val entry = frame.handles[index] as? ReaderHandle ?: trap("expected readable end")
    if (!entry.wire.equivalent(t)) trap("wrong channel type")
    return take(index)
}

internal fun CallScope.lowerChannel(t: Wire, value: ComponentResource): Int {
    if (if (t.kind == Kind.FUTURE) value !is ComponentFuture else value !is ComponentStream) trap("wrong channel kind")
    return give(ReaderHandle(t, value))
}
