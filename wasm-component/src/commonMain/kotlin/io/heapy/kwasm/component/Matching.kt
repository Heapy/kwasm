package io.heapy.kwasm.component

import io.heapy.kwasm.binary.*

internal fun Module.componentType(): ModuleType {
    val requirements = linkedMapOf<String, MutableMap<String, Port>>()
    val spaces = Array(Sort.entries.size) { mutableListOf<Port>() }
    for (import in imports) {
        val port = import.desc.port(this) { functionTypeByTypeIndex(it) }
        val fields = requirements.getOrPut(import.module) { linkedMapOf() }
        val previous = fields.put(import.field, port)
        if (previous != null) checkMatch(port, previous, import.field)
        spaces[port.sort.ordinal].add(port)
    }
    fun port(sort: Sort, index: Int, local: (Int) -> Any): Port {
        val imported = spaces[sort.ordinal]
        return imported.getOrNull(index) ?: Port(sort, CoreType(local(index - imported.size), this))
    }
    val provided = exports.associate { export ->
        export.name to when (val d = export.desc) {
            is ExportDesc.Function -> Port(Sort.CORE_FUNC, CoreType(functionType(d.index), this))
            is ExportDesc.Table -> port(Sort.TABLE, d.index) { tables[it].type }
            is ExportDesc.Memory -> port(Sort.MEMORY, d.index) { memories[it].type }
            is ExportDesc.Global -> port(Sort.GLOBAL, d.index) { globals[it].type }
            is ExportDesc.Tag -> port(Sort.TAG, d.index) { functionTypeByTypeIndex(tags[it].typeIndex) }
        }
    }
    return ModuleType(requirements.mapValues { Interface(it.value) }, Interface(provided))
}

private fun ImportDesc.port(module: Module?, function: (Int) -> FuncType): Port = when (this) {
    is ImportDesc.Function -> Port(Sort.CORE_FUNC, CoreType(function(typeIndex), module))
    is ImportDesc.Table -> Port(Sort.TABLE, CoreType(type, module))
    is ImportDesc.Memory -> Port(Sort.MEMORY, CoreType(type, module))
    is ImportDesc.Global -> Port(Sort.GLOBAL, CoreType(type, module))
    is ImportDesc.Tag -> Port(Sort.TAG, CoreType(function(typeIndex), module))
}

internal fun Decoder.coreType() {
    val decoder = ModuleDecoder(r, limits.core, limits.coreFeatures)
    if (r.peekByte().toInt() != 0x50) {
        if (r.peekByte().toInt() == 0) {
            byte()
            if (r.peekByte().toInt() != 0x50) malformed("expected Core subtype")
        }
        val group = decoder.readComponentGroup(limits.maxTypeNodes)
        scope.budget.charge(group.size)
        group.forEach { scope.add(Ref(Port(Sort.CORE_TYPE, CoreType(it)))) }
        return
    }
    byte()
    val imports = linkedMapOf<String, MutableMap<String, Port>>()
    val exports = linkedMapOf<String, Port>()
    val types = mutableListOf<DefinedType>()
    fun external() = decoder.readExternalType().port(null) { i ->
        types.getOrNull(i) as? FuncType ?: invalid("unknown Core function type $i")
    }
    repeat(count()) {
        when (byte()) {
            0 -> {
                val fields = imports.getOrPut(string()) { linkedMapOf() }
                valid(fields.put(string(), external()) == null) { "duplicate Core import" }
            }
            1 -> {
                val group = decoder.readComponentGroup(limits.maxTypeNodes)
                scope.budget.charge(group.size)
                types.addAll(group)
            }
            2 -> {
                expect(0x10)
                expect(1)
                val depth = index()
                val i = index()
                val type = if (depth == 0) types.getOrNull(i) else {
                    var outer = scope
                    repeat(depth - 1) { outer = outer.parent ?: invalid("unknown outer type scope") }
                    (outer.get(Sort.CORE_TYPE, i).shape as? CoreType)?.type as? DefinedType
                }
                types.add(type ?: invalid("unknown Core type $i"))
            }
            3 -> valid(exports.put(string(), external()) == null) { "duplicate Core export" }
            else -> malformed("unknown Core module type declaration")
        }
    }
    val module = ModuleType(imports.mapValues { Interface(it.value) }, Interface(exports))
    scope.add(Ref(Port(Sort.CORE_TYPE, module)))
}

private fun Limits.matches(expected: Limits) =
    indexType == expected.indexType && shared == expected.shared && min >= expected.min &&
        (expected.max == null || max?.let { it <= checkNotNull(expected.max) } == true)

private fun CoreType.matches(required: CoreType, sort: Sort): Boolean {
    val a = type
    val b = required.type
    val target = required.context
    return when {
        a is FuncType && b is FuncType ->
            if (sort == Sort.CORE_FUNC && target != null) functionTypeMatches(context, a, target, b)
            else functionTypesEquivalent(context, a, target, b)
        a is MemoryType && b is MemoryType -> a.pageSize == b.pageSize && a.limits.matches(b.limits)
        a is TableType && b is TableType -> a.limits.matches(b.limits) &&
            valueTypesEquivalent(context, a.element, target, b.element)
        a is GlobalType && b is GlobalType -> a.mutability == b.mutability &&
            if (a.mutability == Mutability.CONST) valueTypeSubtypeAcross(context, a.type, target, b.type)
            else valueTypesEquivalent(context, a.type, target, b.type)
        else -> a == b
    }
}

internal fun checkMatch(
    actual: Port?,
    required: Port,
    path: String,
    resources: MutableMap<Resource, Resource> = mutableMapOf(),
) {
    if (actual == null) invalid("missing binding '$path'")
    valid(actual.sort == required.sort) { "wrong binding kind for $path" }
    val a = actual.shape
    val b = required.shape
    if (a === b) return
    val ok = when {
        a is CoreType && b is CoreType -> a.matches(b, actual.sort)
        a is Resource && b is Resource -> resources.getOrPut(b) { a } === a
        a is Wire && b is Wire -> b.equivalent(a, resources)
        a is Signature && b is Signature -> b.equivalent(a, resources)
        a is Interface && b is Interface -> {
            b.fields.forEach { (name, port) -> checkMatch(a.fields[name], port, "$path.$name", resources) }
            true
        }
        a is ModuleType && b is ModuleType -> {
            a.imports.forEach { (key, shape) ->
                checkMatch(b.imports[key]?.let { Port(Sort.CORE_INSTANCE, it) }, Port(Sort.CORE_INSTANCE, shape), key)
            }
            checkMatch(Port(Sort.CORE_INSTANCE, a.exports), Port(Sort.CORE_INSTANCE, b.exports), path)
            true
        }
        a is ComponentType && b is ComponentType -> {
            a.imports.forEach { (name, port) -> checkMatch(b.imports[name], port, "$path.$name", resources) }
            checkMatch(Port(Sort.INSTANCE, a.exports), Port(Sort.INSTANCE, b.exports), path, resources)
            true
        }
        else -> false
    }
    valid(ok) { "incompatible binding '$path'" }
}

/** A sub-resource is generative. An alias to an enclosing type retains its provider. */
internal fun Interface.fresh(name: String): Interface {
    val replacements = mutableMapOf<Resource, Resource>()
    for ((_, port) in fields) {
        val resource = port.shape as? Resource ?: continue
        if (port.freshResource) {
            replacements[resource] = Resource(resource.name).also { it.provider = name }
        }
    }
    return substitute(replacements)
}

internal fun Interface.instantiate(
    resources: MutableMap<Resource, Resource>,
    types: Map<Shape, Shape>,
): Interface {
    // Abstract resources and local definitions are generative, including those
    // exported through an instance. A caller never gets access to the private rep.
    val seen = mutableSetOf<Interface>()
    fun visit(type: Interface) {
        if (!seen.add(type)) return
        for ((name, port) in type.fields) {
            when (val t = port.shape) {
                is Resource -> if (t !in resources) resources[t] = resources.getOrPut(t.identity) { Resource(name) }
                is Interface -> visit(t)
                else -> Unit
            }
        }
    }
    visit(this)
    return substitute(resources, types)
}

internal fun Interface.substitute(
    resources: Map<Resource, Resource>,
    types: Map<Shape, Shape> = emptyMap(),
): Interface {
    if (resources.isEmpty() && types.isEmpty()) return this
    val memo = types.toMutableMap()
    fun substituteType(t: Shape): Shape = memo.getOrPut(t) {
        when (t) {
            is Resource -> resources[t] ?: t
            is Wire -> if (!t.containsHandle && types.isEmpty()) t else {
                val parts = t.parts.map { substituteType(it) as Wire }
                val resource = resources[t.resource] ?: t.resource
                if (resource === t.resource && parts == t.parts) t else Wire(t.kind, parts, t.names, resource)
            }
            is Signature -> Signature(
                t.names, t.params.map { substituteType(it) as Wire }, substituteType(t.result) as Wire, t.async,
            )
            is Interface -> Interface(t.fields.mapValues { Port(it.value.sort, substituteType(it.value.shape), it.value.freshResource) })
            else -> t
        }
    }
    return substituteType(this) as Interface
}
