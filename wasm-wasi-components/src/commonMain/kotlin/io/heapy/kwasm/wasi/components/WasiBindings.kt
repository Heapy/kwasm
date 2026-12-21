package io.heapy.kwasm.wasi.components

import io.heapy.kwasm.component.ComponentFunction

/** Only registered operations are linkable. A component cannot acquire a capability by naming it. */
internal class WasiBindings {
    class Member(val signature: String, val function: ComponentFunction)
    val interfaces = mutableMapOf<String, MutableMap<String, Member>>()
}

internal abstract class InterfaceBindings(registry: WasiBindings, name: String) {
    private val members = registry.interfaces.getOrPut(name) { mutableMapOf() }

    protected fun bind(member: String, signature: String, function: ComponentFunction) {
        check(member !in members) { "duplicate WASI binding: $member" }
        members[member] = WasiBindings.Member(signature, function)
    }
}
