package io.heapy.kwasm.component

import io.heapy.kwasm.binary.ByteReader
import io.heapy.kwasm.binary.ModuleDecoder
import io.heapy.kwasm.binary.WasmDecodeException

internal fun decodePlan(bytes: ByteArray, limits: ComponentLimits): Plan =
    Decoder(ByteReader(bytes), Scope(Budget(limits))).component()

internal class Budget(val limits: ComponentLimits) {
    private var left = limits.maxDeclarations
    fun charge(n: Int = 1) {
        valid(n in 0..left) { "component declaration limit exceeded" }
        left -= n
    }
}

internal class Scope(
    val budget: Budget,
    val parent: Scope? = null,
    val typeOnly: Boolean = false,
    val instanceType: Boolean = false,
) {
    val names = VisibleTypes()
    private val values = mutableSetOf<Ref>()
    private val aliases = mutableSetOf<Pair<Ref, String>>()

    fun consume(ref: Ref) {
        valid(values.remove(ref)) { "component value used more than once" }
    }

    fun claimField(instance: Ref, name: String) {
        valid(aliases.add(instance to name)) { "component value '$name' aliased twice" }
    }

    fun finish() {
        valid(values.isEmpty()) { "unused component value" }
    }
    val plan = Plan()
    val depth: Int = (parent?.depth ?: 0) + 1
    val space = Array(Sort.entries.size) { mutableListOf<Ref>() }
    val importKeys = mutableSetOf<String>()
    val exportKeys = mutableSetOf<String>()

    init {
        valid(depth <= budget.limits.maxDepth) { "component nesting limit exceeded" }
    }

    fun get(sort: Sort, index: Int): Ref =
        space[sort.ordinal].getOrNull(index) ?: invalid("unknown $sort index $index")

    fun add(ref: Ref, def: Definition? = null) {
        if (ref.sort == Sort.VALUE && !typeOnly && def !is Definition.Forward) values.add(ref)
        space[ref.sort.ordinal].add(ref)
        if (!typeOnly && def != null) plan.steps.add(ref to def)
    }

    fun type(shape: Shape) = add(Ref(Port(Sort.TYPE, shape)), Definition.Type(shape))
}

internal class Decoder(val r: ByteReader, val scope: Scope) {
    val limits get() = scope.budget.limits
    val plan get() = scope.plan
    fun byte(): Int = r.readByte().toInt() and 255
    fun expect(value: Int) {
        if (byte() != value) malformed("expected 0x${value.toString(16)}")
    }
    fun malformed(message: String): Nothing = throw WasmDecodeException(message, r.absolutePosition)
    fun index(): Int = r.readSize("index")
    fun read(sort: Sort): Ref = scope.get(sort, index()).also {
        if (sort == Sort.VALUE) scope.consume(it)
    }
    fun string(): String = r.readName(limits.maxStringBytes)
    fun count(): Int = r.readSize("vector length", r.remaining).also { scope.budget.charge(it) }

    inline fun <T> optional(block: () -> T): T? = when (byte()) {
        0 -> null
        1 -> block()
        else -> malformed("invalid optional value")
    }

    fun component(): Plan {
        if (r.readU32Le() != 0x6d736100u || r.readU32Le() != 0x1000du) malformed("invalid component preamble")
        while (!r.isEof()) {
            scope.budget.charge()
            val id = byte()
            val section = r.readReader(r.readSize("section length", r.remaining))
            val parser = Decoder(section, scope)
            when (id) {
                0 -> {
                    parser.string()
                    continue
                }
                1 -> {
                    val module = ModuleDecoder(section, limits.core, limits.coreFeatures).decode()
                    scope.add(Ref(Port(Sort.MODULE, module.componentType())), Definition.CoreModule(module))
                }
                4 -> {
                    val nested = Decoder(section, Scope(scope.budget, scope)).component()
                    scope.add(Ref(Port(Sort.COMPONENT, nested.type())), Definition.Nested(nested))
                }
                9 -> parser.start()
                2, 3, 5, 6, 7, 8, 10, 11, 12 -> repeat(parser.count()) {
                    when (id) {
                        2 -> parser.instance(core = true)
                        3 -> parser.coreType()
                        5 -> parser.instance(core = false)
                        6 -> parser.alias()
                        7 -> scope.type(parser.type())
                        8 -> parser.canonical()
                        10 -> parser.declaration(import = true)
                        11 -> parser.export()
                        12 -> parser.literal()
                    }
                }
                else -> malformed("unsupported component section $id")
            }
            if (!section.isEof()) parser.malformed("trailing bytes in section $id")
        }
        scope.finish()
        return plan
    }

    private fun start() {
        val function = read(Sort.FUNCTION)
        val type = function.shape as Signature
        val arity = count()
        valid(arity == type.params.size) { "wrong start argument count" }
        val args = List(arity) { i ->
            read(Sort.VALUE).also {
                valid(type.params[i].equivalent(it.shape as Wire)) { "wrong start argument type at $i" }
            }
        }
        val result = type.result
        val expected = if (result.kind == Kind.UNIT) 0 else 1
        valid(index() == expected) { "wrong start result count" }
        val def = Definition.Start(function, args)
        val ref = Ref(Port(Sort.VALUE, result))
        if (expected == 0) plan.steps.add(ref to def) else scope.add(ref, def)
    }

    private fun literal() {
        val type = value()
        valid(!type.containsHandle) { "literal component value contains handles" }
        val bytes = r.readBytes(r.readSize("component value length", limits.maxTransferBytes))
        readLiteral(type, bytes, limits)
        scope.add(Ref(Port(Sort.VALUE, type)), Definition.Literal(bytes))
    }

    fun sort(core: Boolean = false): Sort {
        if (core || r.peekByte().toInt() == 0) {
            if (!core) expect(0)
            return when (byte()) {
                0 -> Sort.CORE_FUNC
                1 -> Sort.TABLE
                2 -> Sort.MEMORY
                3 -> Sort.GLOBAL
                4 -> Sort.TAG
                16 -> Sort.CORE_TYPE
                17 -> Sort.MODULE
                18 -> Sort.CORE_INSTANCE
                else -> malformed("invalid Core sort")
            }
        }
        return when (byte()) {
            1 -> Sort.FUNCTION
            2 -> Sort.VALUE
            3 -> Sort.TYPE
            4 -> Sort.COMPONENT
            5 -> Sort.INSTANCE
            else -> malformed("invalid component sort")
        }
    }

    fun alias() {
        val sort = sort()
        when (val from = byte()) {
            0, 1 -> {
                if (scope.typeOnly) valid(from == 0 && (sort == Sort.INSTANCE || sort == Sort.TYPE)) {
                    "invalid alias in component type"
                }
                val source = read(if (from == 0) Sort.INSTANCE else Sort.CORE_INSTANCE)
                val field = string()
                val port = (source.shape as Interface).fields[field] ?: invalid("unknown export $field")
                valid(port.sort == sort) { "wrong export kind for $field" }
                if (sort == Sort.VALUE) scope.claimField(source, field)
                scope.add(Ref(port), Definition.Alias(source, field))
            }
            2 -> {
                valid(sort == Sort.TYPE || sort == Sort.CORE_TYPE ||
                    !scope.typeOnly && (sort == Sort.MODULE || sort == Sort.COMPONENT)
                ) { "invalid outer alias sort $sort" }
                var outer = scope
                var crossesComponent = false
                repeat(index()) {
                    if (!outer.instanceType) crossesComponent = true
                    outer = outer.parent ?: invalid("unknown outer scope")
                }
                val target = outer.get(sort, index())
                if (sort == Sort.TYPE && crossesComponent) {
                    valid(!target.shape.capturesResource()) { "outer type captures a component resource" }
                }
                scope.add(target)
            }
            else -> malformed("unknown alias kind")
        }
    }

    private fun instance(core: Boolean) {
        val output = if (core) Sort.CORE_INSTANCE else Sort.INSTANCE
        val instantiate = when (byte()) {
            0 -> true
            1 -> false
            else -> malformed("unknown instance expression")
        }
        val source = if (instantiate) read(if (core) Sort.MODULE else Sort.COMPONENT) else null
        val bindings = linkedMapOf<String, Ref>()
        val keys = mutableSetOf<String>()
        repeat(count()) {
            val name = if (core || instantiate) Name(string()) else externalName()
            val sort = sort(core)
            if (core && instantiate) valid(sort == Sort.CORE_INSTANCE) { "expected a Core instance" }
            if (!instantiate) {
                if (core) valid(sort in Sort.CORE_FUNC..Sort.TAG) { "invalid Core inline export" }
                else requireExternal(name, sort)
            }
            valid(keys.add(if (core) name.text else canonicalName(name.text))) { "duplicate binding ${name.text}" }
            val target = read(sort)
            if (!core && !instantiate) checkAnnotation(name.text, target.shape, bindings)
            bindings[name.text] = target
        }
        if (source == null) {
            val fields = Interface(bindings.mapValues { it.value.port })
            scope.add(Ref(Port(output, fields)), Definition.Inline(bindings))
            return
        }
        valid(++plan.instanceCount <= limits.maxInstances) { "too many instances" }
        val fields = when (val shape = source.shape) {
            is ModuleType -> {
                for ((name, required) in shape.imports) {
                    checkMatch(bindings[name]?.port, Port(Sort.CORE_INSTANCE, required), name)
                }
                shape.exports
            }
            is ComponentType -> {
                val substitution = mutableMapOf<Resource, Resource>()
                val types = mutableMapOf<Shape, Shape>()
                for ((name, required) in shape.imports) {
                    val actual = bindings[name]
                    checkMatch(actual?.port, required, name, substitution)
                    if (required.sort == Sort.TYPE && required.shape is Wire) {
                        types[required.shape] = checkNotNull(actual).shape
                    }
                }
                shape.exports.instantiate(substitution, types)
            }
            else -> invalid("invalid instantiation source")
        }
        scope.add(Ref(Port(output, fields)), Definition.Instantiate(source, bindings))
    }

    fun declaration(import: Boolean) {
        val name = externalName()
        val port = externalType(name.implements ?: name.text)
        requireExternal(name, port.sort)
        checkAnnotation(name.text, port.shape, if (import) plan.imports else plan.exports)
        if (!scope.instanceType) scope.names.check(port, name.text, import)
        val ref = Ref(port, name)
        if (import) {
            valid(scope.importKeys.add(canonicalName(name.text))) { "duplicate import ${name.text}" }
            plan.imports[name.text] = ref
            scope.add(ref, Definition.Import(name.text))
        } else {
            valid(scope.exportKeys.add(canonicalName(name.text))) { "duplicate export ${name.text}" }
            plan.exports[name.text] = ref
            scope.add(ref)
        }
    }

    private fun export() {
        val name = externalName()
        val sort = sort()
        requireExternal(name, sort)
        val source = read(sort)
        val declared = optional { externalType(name.text) }
        if (declared != null) checkMatch(source.port, declared, name.text)
        valid(scope.exportKeys.add(canonicalName(name.text))) { "duplicate export ${name.text}" }
        val exposed = (declared ?: source.port).exportAlias()
        scope.names.check(exposed, name.text, import = false)
        val ref = Ref(exposed, name)
        checkAnnotation(name.text, ref.shape, plan.exports)
        plan.exports[name.text] = ref
        scope.add(ref, Definition.Forward(source))
    }
}
