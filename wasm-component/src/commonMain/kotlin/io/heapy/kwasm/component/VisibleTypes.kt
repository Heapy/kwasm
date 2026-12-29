package io.heapy.kwasm.component

/** The export creates a new name. Resource handles still refer to the original nominal type. */
internal fun Port.exportAlias(): Port {
    if (sort != Sort.TYPE) return this
    return when (val type = shape) {
        is Resource -> Port(sort, Resource(type.name, type.destructor, type.local, type))
        is Wire -> Port(sort, Wire(type.kind, type.parts, type.names, type.resource))
        else -> this
    }
}

/** A nested component is closed over code and types, never another component's live resources. */
internal fun Shape.capturesResource(): Boolean {
    val declared = mutableSetOf<Resource>()
    val used = mutableSetOf<Resource>()
    val seen = mutableSetOf<Shape>()
    fun visit(type: Shape) {
        if (!seen.add(type)) return
        when (type) {
            is Resource -> used += type
            is Signature -> {
                visit(type.arguments)
                visit(type.result)
            }
            is Wire -> if (type.containsHandle) {
                type.resource?.let { used += it }
                type.parts.forEach(::visit)
            }
            is Interface -> for (member in type.fields.values) {
                if (member.freshResource) declared += member.shape as Resource
                visit(member.shape)
            }
            // Component types validate their own scope. Core types have no component handles.
            else -> Unit
        }
    }
    visit(this)
    return !declared.containsAll(used)
}

/** A function can mention only names already made visible on that side of its component. */
internal class VisibleTypes {
    private val imported = mutableSetOf<Shape>()
    private val exported = mutableSetOf<Shape>()

    fun check(port: Port, path: String, import: Boolean) {
        val visible = if (import) imported else exported
        fun value(t: Wire) {
            when (t.kind) {
                Kind.RECORD, Kind.VARIANT, Kind.ENUM, Kind.FLAGS ->
                    valid(t in visible) { "$path uses an unnamed ${t.kind} type" }
                Kind.OWN, Kind.BORROW ->
                    valid(t.resource != null && t.resource in visible) { "$path uses an undeclared resource ${t.resource?.qualified}" }
                else -> t.parts.forEach(::value)
            }
        }
        val visited = mutableSetOf<Interface>()
        fun member(port: Port) {
            val shape = port.shape
            when (shape) {
                is Signature -> {
                    shape.params.forEach(::value)
                    value(shape.result)
                }
                is Wire -> if (port.sort != Sort.VALUE && shape.resource == null) shape.parts.forEach(::value) else value(shape)
                is Interface -> {
                    if (port.sort == Sort.INSTANCE && visited.add(shape)) shape.fields.values.forEach(::member)
                }
                else -> Unit
            }
            if (port.sort == Sort.TYPE) {
                if (import) imported += shape
                exported += shape
            }
        }
        member(port)
    }
}
