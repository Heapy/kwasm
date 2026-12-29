package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.HostSnapshotParticipant
import io.heapy.kwasm.Store
import io.heapy.kwasm.binary.Module

/** Signatures use the normalized WIT syntax emitted by the binding generator. */
@ExperimentalKwasmApi
public class HostInterface {
    internal class Member(val signature: String, val call: ComponentFunction?, val value: Any? = null)
    internal val fields = mutableMapOf<String, Member>()

    public fun function(name: String, signature: String, call: ComponentFunction) {
        define(name, Member(signature, call))
    }

    public fun value(name: String, signature: String, value: Any) {
        define(name, Member(signature, null, value))
    }

    public fun type(name: String, signature: String) {
        define(name, Member(signature, null))
    }

    private fun define(name: String, value: Member) {
        if (fields.containsKey(name)) linkError("duplicate host member '$name'")
        fields[name] = value
    }
}

/**
 * Resolve every host import and prepare the entire instantiation graph before the
 * first Core initializer. Patch fallback is explicit, directional and type checked.
 */
@ExperimentalKwasmApi
public class ComponentLinker {
    private val definitions = mutableMapOf<String, Any>()
    private val fallbacks = mutableMapOf<String, String>()
    private val participants = mutableMapOf<String, HostSnapshotParticipant>()
    private val sinks = mutableMapOf<String, ComponentByteSink>()

    public fun registerParticipant(participant: HostSnapshotParticipant): ComponentLinker = apply {
        require(participant.id.isNotBlank() && participant.id !in participants)
        participants[participant.id] = participant
    }

    public fun registerSink(sink: ComponentByteSink): ComponentLinker = apply {
        require(sink.id.isNotBlank() && sink.id !in sinks)
        sinks[sink.id] = sink
    }

    public fun defineInterface(name: String, body: HostInterface.() -> Unit = {}): ComponentLinker =
        define(name, HostInterface().apply(body))

    public fun defineFunction(name: String, signature: String, call: ComponentFunction): ComponentLinker =
        define(name, HostInterface.Member(signature, call))

    /** Supply reusable, handle-free instantiation data. Each link validates and detaches its own copy. */
    public fun defineValue(name: String, signature: String, value: Any): ComponentLinker =
        define(name, HostInterface.Member(signature, null, value))

    /** Bind a standalone type import. For a fresh abstract resource the signature is its name. */
    public fun defineType(name: String, signature: String): ComponentLinker =
        define(name, HostInterface.Member(signature, null))

    public fun defineModule(name: String, module: Module): ComponentLinker = define(name, module)
    public fun defineComponent(name: String, component: Component): ComponentLinker = define(name, component)

    private fun define(name: String, definition: Any): ComponentLinker = apply {
        if (name in definitions) linkError("duplicate component binding '$name'")
        definitions[name] = definition
    }

    public fun allowPatch(requested: String, provided: String): ComponentLinker = apply {
        val version = requested.substringAfterLast('@', "")
        val other = provided.substringAfterLast('@', "")
        if (!patch.matches(version) || !patch.matches(other) ||
            requested.substringBeforeLast('.') != provided.substringBeforeLast('.') || requested == provided
        ) linkError("incompatible patch rule '$requested' -> '$provided'")
        if (requested in fallbacks) linkError("duplicate patch rule '$requested'")
        fallbacks[requested] = provided
    }

    private fun select(name: String): String = if (name in definitions) name else fallbacks[name] ?: name

    private fun checkType(path: String, actual: String, expected: String) {
        val resolved = owner.replace(expected) { select(it.value) }
        if (actual != resolved) linkError("incompatible type for $path, expected $expected, found $actual")
    }

    private fun ComponentRuntime.member(
        path: String, port: Port, binding: HostInterface.Member?,
        resources: MutableMap<Resource, ResourceType>,
    ): Any {
        if (binding == null) linkError("missing component binding '$path'")
        val type = port.shape
        val required = when (type) {
            is Resource -> type.qualified
            is Signature -> type.render()
            is Wire -> buildString { type.render(this) }
            else -> linkError("unsupported host type for '$path'")
        }
        checkType(path, binding.signature, required)
        if (port.sort == Sort.FUNCTION) return binding.call ?: linkError("expected function '$path'")
        if (port.sort == Sort.VALUE) {
            val value = binding.value ?: linkError("expected value '$path'")
            val data = ValueWriter(limits).encode(type as Wire, value)
            return ValueSlot(this, type, bytes = data)
        }
        if (binding.call != null || binding.value != null) linkError("expected type '$path'")
        return if (type is Resource) resources.getOrPut(type.identity) { ResourceType() } else type
    }

    internal fun link(component: Component, store: Store): ComponentInstance {
        val runtime = ComponentRuntime(component, store, participants.toMap(), sinks.toMap())
        val resources = mutableMapOf<Resource, ResourceType>()
        val args = component.plan.imports.mapValues { (text, ref) ->
            val key = select(if (text in definitions) text else ref.name?.implements ?: text)
            val actual = definitions[key] ?: linkError("unknown component import '$text' (requested '$key')")
            runtime.bindings.add(Binding(text, key, actual))
            val shape = ref.shape
            when {
                shape is Interface && actual is HostInterface -> Namespace(
                    shape.fields.mapValues { (field, port) ->
                        runtime.member("$text#$field", port, actual.fields[field], resources)
                    },
                )
                actual is HostInterface.Member && (ref.sort == Sort.FUNCTION || ref.sort == Sort.TYPE || ref.sort == Sort.VALUE) ->
                    runtime.member(text, ref.port, actual, resources)
                shape is ModuleType && actual is Module -> {
                    checkMatch(Port(Sort.MODULE, actual.componentType()), ref.port, text)
                    actual
                }
                shape is ComponentType && actual is Component -> {
                    checkMatch(Port(Sort.COMPONENT, actual.plan.type()), ref.port, text)
                    Closure(actual.plan, null)
                }
                else -> linkError("wrong component binding kind for '$text'")
            }
        }
        val exports = runtime.prepare(Closure(component.plan, null), args)
        return ComponentInstance(runtime, exports)
    }

    public suspend fun instantiate(component: Component, store: Store = Store()): ComponentInstance =
        link(component, store).also { it.initialize() }

    private companion object {
        val patch = Regex("""0\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)""")
        val owner = Regex("""[a-z][a-z0-9-]*:[a-z][a-z0-9-]*/[a-zA-Z0-9-]+@0\.[0-9]+\.[0-9]+(?=#)""")
    }
}
