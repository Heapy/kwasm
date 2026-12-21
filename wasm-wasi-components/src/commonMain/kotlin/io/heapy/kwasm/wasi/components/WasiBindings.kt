package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentFunction
import io.heapy.kwasm.component.ComponentLinker

/** Only registered operations are linkable. A component cannot acquire a capability by naming it. */
internal class WasiBindings {
    class Member(val signature: String, val function: ComponentFunction)
    val interfaces = mutableMapOf<String, MutableMap<String, Member>>()
    private val types = mutableMapOf<String, MutableMap<String, String>>()

    fun type(instance: String, name: String, signature: String) {
        types.getOrPut(instance) { mutableMapOf() }[name] = signature
    }

    fun install(linker: ComponentLinker) {
        for (name in interfaces.keys + types.keys) {
            linker.defineInterface(name) {
                for ((id, shape) in types[name].orEmpty()) type(id, shape)
                for ((id, op) in interfaces[name].orEmpty()) function(id, op.signature, op.function)
            }
            // Only stable earlier patches in the pinned minor line, checked member by member.
            for (patch in 0 until name.substringAfterLast('.').toInt()) {
                linker.allowPatch(name.substringBeforeLast('.') + ".$patch", name)
            }
        }
    }
}

internal abstract class InterfaceBindings(registry: WasiBindings, name: String) {
    private val members = registry.interfaces.getOrPut(name) { mutableMapOf() }

    protected fun bind(member: String, signature: String, function: ComponentFunction) {
        check(member !in members) { "duplicate WASI binding: $member" }
        members[member] = WasiBindings.Member(signature, function)
    }
}
