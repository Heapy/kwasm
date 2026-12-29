package io.heapy.kwasm.component

import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.ValType.I32

private fun String.isLabel(): Boolean {
    if (isEmpty() || first() !in 'a'..'z' && first() !in 'A'..'Z') return false
    return split('-').all { part ->
        part.isNotEmpty() && (part.all { it in 'a'..'z' || it in '0'..'9' } ||
            part.all { it in 'A'..'Z' || it in '0'..'9' })
    }
}

private fun String.isVersion(): Boolean {
    fun number(text: String) = text.isNotEmpty() && text.all { it in '0'..'9' } &&
        (text.length == 1 || text.first() != '0')
    fun identifiers(text: String, prerelease: Boolean) = text.split('.').all { id ->
        id.isNotEmpty() && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } &&
            (!prerelease || !id.all { it in '0'..'9' } || number(id))
    }
    val version = substringBefore('+')
    if ('+' in this && !identifiers(substringAfter('+'), false)) return false
    if ('-' in version && !identifiers(version.substringAfter('-'), true)) return false
    val numbers = version.substringBefore('-').split('.')
    return numbers.size == 3 && numbers.all(::number)
}

private fun String.isInterfaceName(): Boolean {
    val prefix = substringBefore('@')
    if ('@' in this && !substringAfter('@').isVersion()) return false
    if ('/' !in prefix || !prefix.substringAfter('/').isLabel()) return false
    val parts = prefix.substringBefore('/').split(':')
    return parts.size == 2 && parts.all { it.isLabel() && it.lowercase() == it }
}

internal fun canonicalName(name: String): String {
    val key = name.lowercase().replace("-", "")
    if (!key.startsWith("[method]") && !key.startsWith("[static]")) return key
    val pair = key.substringAfter(']')
    return if (pair.substringBefore('.') == pair.substringAfter('.')) pair.substringBefore('.') else pair
}

private fun String.isPlainName(): Boolean = when {
    startsWith("[constructor]") -> substringAfter(']').isLabel()
    startsWith("[method]") || startsWith("[static]") -> {
        val name = substringAfter(']')
        '.' in name && name.substringBefore('.').isLabel() && name.substringAfter('.').isLabel()
    }
    else -> isLabel()
}

internal fun Decoder.externalName(): Name {
    val prefix = byte()
    if (prefix > 2) malformed("unknown external name encoding")
    val name = string()
    valid(name.isPlainName() || name.isInterfaceName()) { "invalid external name '$name'" }
    var implemented: String? = null
    var external: String? = null
    if (prefix == 2) repeat(count()) {
        when (byte()) {
            0 -> {
                valid(implemented == null) { "duplicate implements attribute" }
                implemented = string().also { valid(it.isInterfaceName()) { "invalid interface name $it" } }
            }
            2 -> {
                valid(external == null) { "duplicate external-id attribute" }
                external = string()
            }
            else -> malformed("unknown name attribute")
        }
    }
    return Name(name, implemented, external)
}

internal fun requireExternal(name: Name, sort: Sort) {
    valid(sort == Sort.MODULE || sort <= Sort.INSTANCE) { "invalid external sort $sort" }
    if (name.implements != null) valid(sort == Sort.INSTANCE && name.text.isLabel()) {
        "implements requires a plain instance name"
    }
    if (name.text.startsWith('[')) valid(sort == Sort.FUNCTION) { "expected function for ${name.text}" }
}

private fun Decoder.label(keys: MutableSet<String>): String = string().also {
    valid(it.isLabel() && keys.add(canonicalName(it))) { "invalid or duplicate label '$it'" }
}

internal inline fun <reified T : Shape> Decoder.typeIndex(): T =
    read(Sort.TYPE).shape as? T ?: invalid("component type index has wrong kind")

internal fun Decoder.externalType(name: String): Port {
    val sort = sort()
    var fresh = false
    val shape: Shape = when (sort) {
        Sort.TYPE -> when (byte()) {
            0 -> read(Sort.TYPE).shape
            1 -> Resource(name).also { fresh = true }
            else -> malformed("invalid type bound")
        }
        Sort.VALUE -> {
            // The pinned tools emit primitive types directly. The draft also has explicit value bounds.
            val wire = when (r.peekByte().toInt()) {
                0 -> { byte(); scope.get(Sort.VALUE, index()).shape as Wire }
                1 -> { byte(); value() }
                else -> value()
            }
            valid(!wire.containsBorrow) { "borrowed handle in value definition" }
            wire
        }
        Sort.INSTANCE -> typeIndex<Interface>().fresh(name)
        Sort.FUNCTION -> typeIndex<Signature>()
        Sort.COMPONENT -> typeIndex<ComponentType>()
        Sort.MODULE -> read(Sort.CORE_TYPE).shape as? ModuleType ?: invalid("expected module type")
        else -> malformed("unsupported component external")
    }
    return Port(sort, shape, fresh)
}

internal fun Decoder.value(): Wire {
    val type = r.readS33()
    if (type in -13L..-1L) return Wire.primitive[-type.toInt() - 1]
    if (type < 0 || type > Int.MAX_VALUE) malformed("invalid component value type $type")
    return scope.get(Sort.TYPE, type.toInt()).shape as? Wire ?: invalid("expected a value type")
}

internal fun Decoder.result(): Wire = when (byte()) {
    0 -> value().also { valid(!it.containsBorrow) { "borrowed handle in function result" } }
    1 -> Wire.unit.also { expect(0) }
    else -> malformed("invalid result list")
}

private fun Decoder.fields(variant: Boolean): Pair<List<String>, List<Wire>> {
    val keys = mutableSetOf<String>()
    val names = mutableListOf<String>()
    val parts = mutableListOf<Wire>()
    repeat(count()) {
        names += label(keys)
        parts += if (variant) {
            val p = optional { value() } ?: Wire.unit
            expect(0)
            p
        } else value()
    }
    return names to parts
}

internal fun Decoder.type(): Shape {
    val code = byte()
    val wire = when (code) {
        in 0x73..0x7f -> Wire.primitive[0x7f - code]
        0x72, 0x71 -> {
            val (names, parts) = fields(code == 0x71)
            valid(parts.isNotEmpty()) { "empty record or variant" }
            Wire(if (code == 0x72) Kind.RECORD else Kind.VARIANT, parts, names)
        }
        0x70 -> Wire(Kind.LIST, listOf(value()))
        0x6f -> Wire(Kind.TUPLE, List(count()) { value() }).also {
            valid(it.parts.isNotEmpty()) { "empty tuple" }
        }
        0x6e, 0x6d -> {
            val size = count()
            val keys = mutableSetOf<String>()
            valid(size > 0 && (code != 0x6e || size <= 32)) { "invalid flags or enum length" }
            Wire(if (code == 0x6e) Kind.FLAGS else Kind.ENUM, names = List(size) { label(keys) })
        }
        0x6b -> Wire(Kind.OPTION, listOf(value()))
        0x6a -> Wire(Kind.RESULT, List(2) { optional { value() } ?: Wire.unit })
        0x69, 0x68 -> Wire(if (code == 0x69) Kind.OWN else Kind.BORROW, resource = typeIndex<Resource>())
        0x66, 0x65 -> {
            val part = optional { value() } ?: Wire.unit
            valid(!part.containsBorrow && !(part.kind == Kind.CHAR && code == 0x66)) {
                "invalid element in stream or future"
            }
            Wire(if (code == 0x66) Kind.STREAM else Kind.FUTURE, listOf(part))
        }
        0x63 -> {
            val key = value()
            val element = value()
            valid((key.kind <= Kind.U64 || key.kind == Kind.STRING || key.kind == Kind.CHAR) &&
                !element.containsHandle) { "invalid map key or value" }
            Wire(Kind.MAP, listOf(key, element))
        }
        0x40, 0x43 -> {
            val (names, params) = fields(variant = false)
            val result = result()
            valid(params.sumOf { it.weight } + result.weight <= limits.maxTypeNodes) { "function type too large" }
            return Signature(names, params, result, code == 0x43)
        }
        0x3f -> {
            valid(!scope.typeOnly) { "concrete resource in abstract type" }
            expect(0x7f)
            val destructor = optional { read(Sort.CORE_FUNC) }
            valid(destructor == null || destructor.funcType == FuncType(listOf(I32), emptyList())) {
                "invalid resource destructor"
            }
            return Resource("resource", destructor, local = true)
        }
        0x41, 0x42 -> {
            val child = Decoder(r, Scope(scope.budget, scope, typeOnly = true, instanceType = code == 0x42))
            repeat(count()) {
                when (byte()) {
                    0 -> child.coreType()
                    1 -> child.scope.type(child.type())
                    2 -> child.alias()
                    3 -> {
                        valid(code == 0x41) { "import in instance type" }
                        child.declaration(import = true)
                    }
                    4 -> child.declaration(import = false)
                    else -> malformed("unknown type declaration")
                }
            }
            val shape = child.plan.type()
            return if (code == 0x41) shape else shape.exports
        }
        else -> malformed("unknown component type 0x${code.toString(16)}")
    }
    valid(wire.depth <= limits.maxDepth && wire.weight <= limits.maxTypeNodes) { "component type exceeds limits" }
    return wire
}

internal fun checkAnnotation(text: String, shape: Shape, previous: Map<String, Ref>) {
    if (!text.startsWith('[')) return
    val resourceName = text.substringAfter(']').substringBefore('.')
    val resource = previous[resourceName]?.shape as? Resource ?: invalid("unknown resource '$resourceName'")
    val function = shape as? Signature ?: invalid("expected function '$text'")
    when {
        text.startsWith("[method]") -> {
            val first = function.params.firstOrNull()
            valid(function.names.firstOrNull() == "self" && first?.kind == Kind.BORROW && first.resource?.identity === resource.identity) {
                "invalid receiver for '$text'"
            }
        }
        text.startsWith("[constructor]") -> {
            val result = function.result
            val own = if (result.kind == Kind.RESULT) result.parts.first() else result
            valid(own.kind == Kind.OWN && own.resource?.identity === resource.identity) { "invalid constructor '$text'" }
        }
    }
}
