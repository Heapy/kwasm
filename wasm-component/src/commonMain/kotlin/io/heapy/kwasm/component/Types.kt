package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType

/** A type index is distinct from a function, instance or component with that type. */
internal sealed interface Shape

internal enum class Kind {
    BOOL, S8, U8, S16, U16, S32, U32, S64, U64, F32, F64, CHAR, STRING,
    RECORD, VARIANT, LIST, TUPLE, FLAGS, ENUM, OPTION, RESULT, OWN, BORROW, STREAM, FUTURE, MAP, UNIT,
}

internal class Resource(
    val name: String,
    val destructor: Ref? = null,
    val local: Boolean = false,
    alias: Resource? = null,
) : Shape {
    val identity: Resource = alias?.identity ?: this
    var provider: String? = alias?.provider
    val qualified: String get() = provider?.let { "$it#$name" } ?: name
}

/** A node in a bounded DAG. Never recursively hash a user-controlled type graph. */
internal class Wire(
    val kind: Kind,
    val parts: List<Wire> = emptyList(),
    val names: List<String> = emptyList(),
    val resource: Resource? = null,
) : Shape {
    val cases: List<Wire> get() = if (kind == Kind.OPTION) listOf(unit, parts.single()) else parts
    val caseNames: List<String> get() = when (kind) {
        Kind.OPTION -> listOf("none", "some")
        Kind.RESULT -> listOf("ok", "err")
        else -> names
    }
    val depth: Int = 1 + (parts.maxOfOrNull { it.depth } ?: 0)
    val weight: Long = 1L + parts.sumOf { it.weight } + names.size
    val containsBorrow: Boolean = kind == Kind.BORROW || parts.any { it.containsBorrow }
    val containsHandle: Boolean = resource != null || kind == Kind.FUTURE || kind == Kind.STREAM || parts.any { it.containsHandle }
    val hasPointer: Boolean = when (kind) {
        Kind.STRING, Kind.LIST, Kind.MAP -> true
        Kind.STREAM, Kind.FUTURE -> false
        else -> parts.any { it.hasPointer }
    }

    private val narrow by lazy(LazyThreadSafetyMode.PUBLICATION) { buildLayout(Pointer.P32) }
    private val wide = if (hasPointer) lazy(LazyThreadSafetyMode.PUBLICATION) { buildLayout(Pointer.P64) } else null

    fun layout(pointer: Pointer): Layout =
        if (pointer == Pointer.P64 && wide != null) wide.value else narrow

    fun equivalent(other: Wire, resources: Map<Resource, Resource> = emptyMap()): Boolean =
        this === other || kind == other.kind && names == other.names &&
            (resource?.let { resources[it] ?: it }?.identity === other.resource?.identity) && parts.size == other.parts.size &&
            parts.indices.all { parts[it].equivalent(other.parts[it], resources) }

    fun render(out: StringBuilder) {
        if (kind == Kind.UNIT) {
            out.append('_')
            return
        }
        out.append(kind.name.lowercase())
        if (resource != null) {
            out.append('(').append(resource.qualified).append(')')
        } else if (parts.isNotEmpty() || names.isNotEmpty()) {
            out.append('(')
            for (i in 0..<maxOf(parts.size, names.size)) {
                if (i != 0) out.append(',')
                if (i < names.size) {
                    out.append(names[i])
                    if (i < parts.size) out.append(':')
                }
                if (i < parts.size) parts[i].render(out)
                valid(out.length <= 1_048_576) { "expanded component signature exceeds limit" }
            }
            out.append(')')
        }
    }

    companion object {
        val primitive = Kind.entries.takeWhile { it != Kind.RECORD }.map { Wire(it) }
        val unit = Wire(Kind.UNIT)
    }
}

internal class Signature(
    val names: List<String>,
    val params: List<Wire>,
    val result: Wire,
    val async: Boolean,
) : Shape {
    val arguments: Wire = Wire(Kind.TUPLE, params)

    fun equivalent(other: Signature, resources: Map<Resource, Resource> = emptyMap()): Boolean =
        names == other.names && async == other.async && result.equivalent(other.result, resources) &&
            params.indices.all { params[it].equivalent(other.params[it], resources) }

    fun render(): String = buildString {
        if (async) append("async ")
        append('(')
        params.forEachIndexed { index, type ->
            if (index != 0) append(',')
            append(names[index]).append(':')
            type.render(this)
        }
        append(")->")
        result.render(this)
    }
}

internal class Interface(val fields: Map<String, Port>) : Shape
internal class ComponentType(val imports: Map<String, Port>, val exports: Interface) : Shape
internal class CoreType(val type: Any, val context: io.heapy.kwasm.binary.Module? = null) : Shape
internal class ModuleType(val imports: Map<String, Interface>, val exports: Interface) : Shape

internal enum class Sort {
    FUNCTION, VALUE, TYPE, COMPONENT, INSTANCE, CORE_FUNC, TABLE, MEMORY, GLOBAL, TAG, CORE_TYPE, MODULE, CORE_INSTANCE,
}

@ExperimentalKwasmApi
public data class ComponentName(
    public val text: String,
    public val implements: String? = null,
    public val externalId: String? = null,
)

internal typealias Name = ComponentName
internal class Port(val sort: Sort, val shape: Shape, val freshResource: Boolean = false)
internal class Ref(val port: Port, val name: Name? = null) {
    val sort get() = port.sort
    val shape get() = port.shape
    val coreType get() = (shape as CoreType).type
    val funcType get() = coreType as FuncType
}

internal fun coreFunction(params: List<ValType>, results: List<ValType>): Port =
    Port(Sort.CORE_FUNC, CoreType(FuncType(params, results)))

internal class Plan {
    var contextType: ValType? = null
    val imports = linkedMapOf<String, Ref>()
    val exports = linkedMapOf<String, Ref>()
    val steps = mutableListOf<Pair<Ref, Definition>>()
    var instanceCount = 0
    fun type() = ComponentType(imports.mapValues { it.value.port }, Interface(exports.mapValues { it.value.port }))
}

/** References are resolved once during validation. An activation only holds values for its own definitions. */
internal sealed interface Definition {
    class Start(val function: Ref, val args: List<Ref>) : Definition
    class Literal(val bytes: ByteArray) : Definition
    class CoreModule(val module: io.heapy.kwasm.binary.Module) : Definition
    class Nested(val plan: Plan) : Definition
    class Instantiate(val source: Ref, val args: Map<String, Ref>) : Definition
    class Inline(val members: Map<String, Ref>) : Definition
    class Alias(val source: Ref, val field: String) : Definition
    class Forward(val source: Ref) : Definition
    class Import(val name: String) : Definition
    class Type(val shape: Shape) : Definition
}
