package io.heapy.kwasm.component

/** A field name belongs to its record type. Declaration order is preserved on the wire. */
public data class ComponentRecord(public val fields: Map<String, Any?>) {
    public constructor(vararg fields: Pair<String, Any?>) : this(mapOf(*fields))
    public operator fun get(name: String): Any? = fields.getValue(name)
}

/** The unit payload is distinct from the payload of a nested option. */
public data class ComponentVariant(public val case: String, public val value: Any? = Unit)

/** Ownership moves on an own handle. A borrow is valid only for the duration of a call. */
public interface ComponentResource {
    public suspend fun drop() {}
}

/** A read returns null at end of stream. Implementations must respect the consumer's bound. */
public interface ComponentStream : ComponentResource {
    public suspend fun read(maxElements: Int): List<Any?>?

    /** Acknowledge a chunk only after [sink] has applied its effects. */
    public suspend fun consume(maxElements: Int, sink: suspend (List<Any?>) -> Unit) {
        while (true) sink(read(maxElements) ?: break)
    }
}

/** Reading consumes the only result. Dropping the reader cancels any pending transfer. */
public interface ComponentFuture : ComponentResource {
    public suspend fun await(): Any?
}

public class ComponentLinkException(message: String) : IllegalArgumentException(message)
public class ComponentCancelled : Exception("component task cancelled")
public class ComponentTrap(message: String) : IllegalStateException(message)

public fun interface ComponentFunction {
    public suspend fun call(arguments: List<Any?>): Any?
}
