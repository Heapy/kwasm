package io.heapy.kwasm.component

/** All aliases of a linear component value share one slot. Initializers claim their inputs at link time. */
internal class ValueSlot(
    val runtime: ComponentRuntime,
    val type: Wire,
    val origin: Activation? = null,
    var bytes: ByteArray? = null,
) {
    val resources = mutableListOf<Handle>()
    var claimed = false
        private set

    init {
        if (runtime.values.size >= runtime.limits.maxDeclarations) linkError("too many component values")
        runtime.values.add(this)
    }

    fun claim(): ValueSlot {
        if (claimed) linkError("component value bound to multiple initializers")
        claimed = true
        return this
    }

    private fun own(wire: Wire, value: ComponentResource, restoring: Boolean = false): Handle {
        val nominal = wire.resource?.let { checkNotNull(origin).resource(it) }
        if (value is GuestResource && (nominal !== value.type || value.dropped)) trap("wrong resource in start result")
        val handle = Handle(value, nominal)
        runtime.acquire(handle, restoring)
        resources.add(handle)
        return handle
    }

    fun assign(value: Any?) {
        check(bytes == null)
        bytes = ValueWriter(runtime.limits) { t, v -> own(t, v) }.encode(type, value)
    }

    fun restore(data: ByteArray, handle: (Wire) -> ComponentResource) {
        if (claimed) malformedState("an initializer argument cannot remain live")
        readLiteral(type, data, runtime.limits) { t -> own(t, handle(t), restoring = true).value }
        bytes = data
    }

    fun take(): Any {
        val data = bytes ?: trap("component value already consumed")
        var index = 0
        val result = readLiteral(type, data, runtime.limits) { resources[index++].value }
        check(index == resources.size)
        bytes = null
        for (resource in resources) runtime.release(resource)
        resources.clear()
        return result
    }

    suspend fun dispose() {
        var failure: Throwable? = null
        for (resource in resources.asReversed()) {
            runtime.release(resource)
            try {
                resource.dispose()
            } catch (cleanup: Throwable) {
                if (failure == null) failure = cleanup else failure.addSuppressed(cleanup)
            }
        }
        resources.clear()
        bytes = null
        failure?.let { throw it }
    }
}
