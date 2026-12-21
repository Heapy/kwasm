package io.heapy.kwasm.component

import io.heapy.kwasm.ExternalValue
import io.heapy.kwasm.GuestSuspended
import io.heapy.kwasm.HostSnapshotHooks
import io.heapy.kwasm.snapshot.SnapshotLimits

/** Resolve symbolic identities from the validated plan, never from host object hash codes. */
internal open class GraphIndex(
    val runtime: ComponentRuntime,
    val limits: SnapshotLimits,
    val hooks: HostSnapshotHooks?,
) {
    val scheduler = runtime.scheduler
    val frames = runtime.activations
    val policy = runtime.limits
    val wires = mutableListOf<Wire>()
    val resources = mutableListOf<Pair<String, ResourceType>>()
    private val seen = mutableSetOf<Wire>()
    private val types = mutableSetOf<ResourceType>()

    init {
        for (frame in frames) {
            for ((ref, def) in frame.plan.steps) {
                when (val type = ref.shape) {
                    is Signature -> signature(frame, type)
                    is Wire -> visit(frame, type)
                    is Resource -> resource(frame, type)
                    else -> Unit
                }
                when (def) {
                    is Lower -> signature(frame, def.type)
                    is Builtin -> {
                        def.resource?.let { resource(frame, it) }
                        def.data?.let { visit(frame, it) }
                    }
                    else -> Unit
                }
            }
            seen.clear()
        }
    }

    private fun signature(frame: Activation, type: Signature) {
        visit(frame, type.arguments)
        visit(frame, type.result)
    }

    private fun resource(frame: Activation, resource: Resource) {
        val type = frame.resource(resource)
        if (types.add(type)) resources.add(resource.qualified to type)
    }

    private fun visit(frame: Activation, wire: Wire) {
        if (!seen.add(wire)) return
        if (wire.kind == Kind.STREAM || wire.kind == Kind.FUTURE) wires.add(wire)
        wire.resource?.let { resource(frame, it) }
        wire.parts.forEach { visit(frame, it) }
    }

    fun handle(frame: Activation, id: Int): Handle = frame.handles.slots.getOrNull(id)
        ?: malformedState("invalid restored handle $id")

    fun definition(frame: Activation, definition: Definition): Int =
        frame.plan.steps.indexOfFirst { it.second === definition }.also {
            if (it < 0) invalidState("missing canonical operation")
        }

    fun blocked(frame: Activation, saved: GuestSuspended): Builtin {
        val binding = saved.owner.imports.functions[saved.pending.functionIndex]
        for ((ref, op) in frame.plan.steps) {
            if (op is Builtin && (frame.core(ref) as ExternalValue.Function).binding === binding) return op
        }
        malformedState("suspended import is not a canonical operation of its thread")
    }
}
