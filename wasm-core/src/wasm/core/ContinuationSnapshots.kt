package io.heapy.kwasm

import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.valueTypeSubtypeAcross

/** Exactly one of entry or frames denotes a live continuation. Both absent denotes consumption. */
@ExperimentalKwasmApi
@InternalKwasmApi
public class RuntimeContinuationSnapshot(
    public val entry: Value.Ref.Func?,
    public val bound: List<Value>,
    public val values: List<Value>,
    public val frames: List<RuntimeFrameSnapshot>,
    /** Graph indices in call order. Omitted when every frame belongs to the handle's owner. */
    public val frameMembers: IntArray? = null,
) {
    public val size: Int get() = (if (entry == null) 0 else 1) + bound.size + values.size +
        frames.sumOf { it.localCount + it.controls.count { control -> control.caughtException != null } }

    public val heapBytes: Long get() = GcHeapCost.continuation(
        bound.size.toLong() + values.size + frames.sumOf { it.localCount.toLong() } + if (entry == null) 0 else 1,
        frames.size, frames.sumOf { it.controls.size.toLong() },
    )

    public inline fun visitValues(visit: (Value) -> Unit) {
        entry?.let(visit)
        bound.forEach(visit)
        values.forEach(visit)
        for (frame in frames) {
            frame.locals().forEach(visit)
            for (control in frame.controls) control.caughtException?.let { visit(Value.Ref.Exn(it)) }
        }
    }
}

internal fun Instance.validateContinuation(node: GuestContinuation) {
    val body = node.body ?: return
    val type = module.continuationType(node.typeIndex)
    val entry = body.entry
    val params: List<ValType>
    val results: List<ValType>
    val parameterModule: Module
    val resultModule: Module
    if (entry != null) {
        val context = entry.owner ?: this
        parameterModule = context.module
        resultModule = context.module
        if (entry.index !in 0 until context.functionCount || body.frames.isNotEmpty() || body.values.isNotEmpty()) {
            throw SnapshotStateException("invalid continuation entry")
        }
        val target = context.functionType(entry.index)
        params = target.params
        results = target.results
    } else {
        val frames = body.frames.map { frame ->
            BoundFrame(frame, body.locals.subList(frame.localsBase, frame.localsBase + frame.localCount))
        }
        // A suspend takes arguments in the innermost frame, then returns through the outermost.
        val leaf = body.frames.last()
        val top = leaf.controls.last()
        params = when (val site = top.body.getOrNull(top.pc - 1)) {
            is Instr.Suspend -> {
                val tag = leaf.instance.tags[site.tagIndex]
                parameterModule = tag.typeContext ?: leaf.instance.module
                tag.type.results
            }
            is Instr.Switch -> {
                parameterModule = leaf.instance.module
                val back = parameterModule.continuationType(site.typeIndex).params.last().continuationIndex()
                parameterModule.continuationType(back).params
            }
            else -> throw SnapshotStateException("captured stack has no suspension site")
        }
        resultModule = body.frames.first().instance.module
        results = body.frames.first().type.results
        validateSnapshotOperands(frames, body.values, null, suspendedResults = params.size)
    }
    val offset = body.bound.size
    if (params.size - offset != type.params.size || results.size != type.results.size ||
        body.bound.indices.any { !body.bound[it].matches(params[it], parameterModule) } ||
        type.params.indices.any { !valueTypeSubtypeAcross(module, type.params[it], parameterModule, params[it + offset]) } ||
        results.indices.any { !valueTypeSubtypeAcross(resultModule, results[it], module, type.results[it]) }
    ) throw SnapshotStateException("continuation signature or bound arguments do not match type ${node.typeIndex}")
}
