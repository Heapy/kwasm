package io.heapy.kwasm.binary

/** Shared index space for escaped references. It has no edge back to code, data or a live instance. */
internal class TypeSpace(val types: List<DefinedType>, recursionGroups: List<RecursionGroup>) {
    // A plain type declaration is a singleton recursion group. Only modules
    // with multi-member groups need an index to recover their boundaries.
    private val groupByType: Array<RecursionGroup?>? =
        if (recursionGroups.none { it.size > 1 }) null else {
            arrayOfNulls<RecursionGroup>(types.size).also { groups ->
                for (group in recursionGroups) {
                    if (group.size > 1) groups.fill(group, group.startTypeIndex, group.startTypeIndex + group.size)
                }
            }
        }

    internal fun groupAt(index: Int): RecursionGroup? = groupByType?.get(index)
}

/**
 * In-memory representation of a decoded WebAssembly module.
 *
 * A [Module] can only be created by [decode], which performs binary decoding
 * followed by the pure validation phase. Its collections are immutable and the
 * exact original bytes are retained for snapshot module-hash binding.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class Module internal constructor(
    /** Flattened unified type index space (function, struct, and array types). */
    types: List<DefinedType>,
    /** Recursive groups as ranges into [types]. */
    recursionGroups: List<RecursionGroup>,
    imports: List<Import>,
    internal val compactImports: Boolean,
    internal val customPageSizes: Boolean,
    internal val validationFeatures: ModuleFeatures,
    functions: List<Function>,
    tables: List<Table>,
    memories: List<Memory>,
    globals: List<Global>,
    tags: List<Tag>,
    exports: List<Export>,
    public val startFunction: Int?,
    elementSegments: List<ElementSegment>,
    dataSegments: List<DataSegment>,
    public val dataCount: Int?,
    customSections: List<CustomSection>,
    public val encodedSizeBytes: Int,
    // The builder owns this exact encoded range. No public method exposes its backing array.
    originalBytes: ByteArray,
) {
    // Publish a complete layout atomically. Concurrent restores can only
    // replace one another's optional cache entry.
    @kotlin.concurrent.Volatile
    internal var inspectedSite: InstructionState? = null

    public val types: List<DefinedType> = types.mapIndexed(::freezeDefinedType).frozen()
    public val recursionGroups: List<RecursionGroup> = recursionGroups.frozen()

    internal val typeSpace = TypeSpace(this.types, this.recursionGroups)

    public val imports: List<Import> = imports.frozen()
    internal val localFunctions = LocalFunctions(functions, this.types)
    public val functions: List<Function> get() = localFunctions
    public val tables: List<Table> = tables.map {
        it.copy(init = freezeInstructions(it.init))
    }.frozen()
    public val memories: List<Memory> = memories.frozen()
    public val globals: List<Global> = globals.map {
        it.copy(init = freezeInstructions(it.init))
    }.frozen()
    public val tags: List<Tag> = tags.frozen()
    public val exports: List<Export> = exports.frozen()

    private val exportsByName = if (this.exports.isEmpty()) emptyMap() else this.exports.associateBy { it.name }
    internal val hasDuplicateExportNames: Boolean get() = exportsByName.size != exports.size

    /** Look up the declaration. Each instance resolves its index against its own state. */
    public fun export(name: String): Export? = exportsByName[name]

    public val elementSegments: List<ElementSegment> =
        elementSegments.map(::freezeElementSegment).frozen()
    public val dataSegments: List<DataSegment> =
        dataSegments.map(::freezeDataSegment).frozen()
    public val customSections: List<CustomSection> = customSections.frozen()
    private val encodedModule: ByteArray = originalBytes

    // Validation and lowering can run without computing a digest.
    private val encodedDigest: ByteArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        sha256(encodedModule)
    }

    /** The digest is shared across stores. Only a detached copy may leave the module. */
    @io.heapy.kwasm.InternalKwasmApi
    public fun encodedSha256(): ByteArray = encodedDigest.copyOf()

    /** A defensive copy of the exact bytes used to create this module. */
    public fun encodedBytes(): ByteArray = encodedModule.copyOf()

    /**
     * Lazily decoded standard `name` custom section. Malformed name-section
     * payloads are ignored because custom-section contents are non-normative.
     */
    public val nameSection: NameSection? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        this.customSections.firstOrNull { it.name == "name" }?.decodeNameSectionOrNull()
    }

    /** Number of imported functions (prepending the local function index space). */
    public val importedFunctionCount: Int = this.imports.count { it.desc is ImportDesc.Function }
    public val importedTableCount: Int = this.imports.count { it.desc is ImportDesc.Table }
    public val importedMemoryCount: Int = this.imports.count { it.desc is ImportDesc.Memory }
    private val importedGlobalTypes = this.imports.mapNotNull { (it.desc as? ImportDesc.Global)?.type }
    public val importedGlobalCount: Int = importedGlobalTypes.size
    public val importedTagCount: Int = this.imports.count { it.desc is ImportDesc.Tag }

    // Validation and lowering share the absolute index space. Local globals already
    // have a dense table and need no second copy of their type references.
    internal fun globalType(index: Int): GlobalType = if (index < importedGlobalCount) {
        importedGlobalTypes[index]
    } else globals[index - importedGlobalCount].type

    // Imports of other kinds do not occupy slots in the function index space.
    private val importedFunctionTypes = IntArray(importedFunctionCount).also { indices ->
        var index = 0
        for (import in this.imports) {
            val desc = import.desc
            if (desc is ImportDesc.Function) indices[index++] = desc.typeIndex
        }
    }

    /** Type index for a function by absolute function index (imports + locals). */
    public fun functionTypeIndex(absFuncIndex: Int): Int {
        require(absFuncIndex >= 0) { "negative function index $absFuncIndex" }
        if (absFuncIndex < importedFunctionCount) return importedFunctionTypes[absFuncIndex]
        return functions[absFuncIndex - importedFunctionCount].typeIndex
    }

    public fun definedType(typeIndex: Int): DefinedType =
        types.getOrNull(typeIndex)
            ?: throw IndexOutOfBoundsException("unknown type index $typeIndex (size ${types.size})")

    public fun functionTypeByTypeIndex(typeIndex: Int): FuncType =
        definedType(typeIndex) as? FuncType
            ?: throw IllegalArgumentException("type index $typeIndex is not a function type")

    public fun functionType(absFuncIndex: Int): FuncType =
        functionTypeByTypeIndex(functionTypeIndex(absFuncIndex))

    public companion object {
        /** Decode and validate a WebAssembly binary module. */
        public fun decode(
            bytes: ByteArray,
            validationLimits: ModuleValidationLimits = ModuleValidationLimits(),
            features: ModuleFeatures = ModuleFeatures(),
        ): Module = ModuleDecoder.decode(bytes, validationLimits, features)
    }
}

internal class ModuleBuilder(private val features: ModuleFeatures = ModuleFeatures(wideArithmetic = true)) {
    val types: MutableList<DefinedType> = mutableListOf()
    val recursionGroups: MutableList<RecursionGroup> = mutableListOf()
    val imports: MutableList<Import> = mutableListOf()
    var compactImports: Boolean = false
    var customPageSizes: Boolean = false
    val functions: MutableList<Function> = mutableListOf()
    val tables: MutableList<Table> = mutableListOf()
    val memories: MutableList<Memory> = mutableListOf()
    val globals: MutableList<Global> = mutableListOf()
    val tags: MutableList<Tag> = mutableListOf()
    val exports: MutableList<Export> = mutableListOf()
    var startFunction: Int? = null
    val elementSegments: MutableList<ElementSegment> = mutableListOf()
    val dataSegments: MutableList<DataSegment> = mutableListOf()
    var dataCount: Int? = null
    val customSections: MutableList<CustomSection> = mutableListOf()

    fun build(bytes: ByteArray): Module = buildOwned(bytes.copyOf())

    /** The decoder already holds a private copy. Never pass a caller-owned array here. */
    fun buildOwned(bytes: ByteArray): Module =
        Module(
            types = types,
            recursionGroups = recursionGroups,
            imports = imports,
            compactImports = compactImports,
            customPageSizes = customPageSizes,
            validationFeatures = features,
            functions = functions,
            tables = tables,
            memories = memories,
            globals = globals,
            tags = tags,
            exports = exports,
            startFunction = startFunction,
            elementSegments = elementSegments,
            dataSegments = dataSegments,
            dataCount = dataCount,
            customSections = customSections,
            encodedSizeBytes = bytes.size,
            originalBytes = bytes,
        )
}

private fun CustomSection.decodeNameSectionOrNull(): NameSection? {
    return try {
        val reader = payload.reader()
        var names = NameSection()
        var lastKind = -1
        while (!reader.isEof()) {
            val kind = reader.readByte().toInt() and 0xFF
            if (kind <= lastKind) return null
            lastKind = kind
            val size = reader.readSize("name subsection size", reader.remaining)
            val subsection = reader.readReader(size)
            names = when (kind) {
                0 -> names.copy(moduleName = subsection.readName())
                1 -> names.copy(functionNames = subsection.directNames())
                2 -> names.copy(localNames = subsection.indirectNames())
                3 -> names.copy(labelNames = subsection.indirectNames())
                4 -> names.copy(typeNames = subsection.directNames())
                5 -> names.copy(tableNames = subsection.directNames())
                6 -> names.copy(memoryNames = subsection.directNames())
                7 -> names.copy(globalNames = subsection.directNames())
                8 -> names.copy(elementNames = subsection.directNames())
                9 -> names.copy(dataNames = subsection.directNames())
                10 -> names.copy(fieldNames = subsection.indirectNames())
                11 -> names.copy(tagNames = subsection.directNames())
                else -> continue // Future subsections are opaque, but still size-bounded.
            }
            if (!subsection.isEof()) return null
        }
        names
    } catch (_: WasmDecodeException) {
        null
    }
}

private fun ByteReader.directNames(): Map<Int, String> = readNameMap { readName() }
private fun ByteReader.indirectNames(): Map<Int, Map<Int, String>> = readNameMap { directNames() }

/** Each level of a direct or indirect name map has its own increasing u32 index space. */
private inline fun <T> ByteReader.readNameMap(readValue: ByteReader.() -> T): Map<Int, T> {
    val count = readSize("name map count", remaining)
    return buildMap {
        var previous = 0u
        repeat(count) { entry ->
            val index = readU32()
            if (entry > 0 && index <= previous) fail("name map indices must be strictly increasing")
            previous = index
            put(index.toInt(), readValue())
        }
    }
}

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Import(
    public val module: String,
    public val field: String,
    public val desc: ImportDesc,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class ImportDesc {
    public data class Function(public val typeIndex: Int, public val exact: Boolean = false) : ImportDesc()
    public data class Table(public val type: TableType) : ImportDesc()
    public data class Memory(public val type: MemoryType) : ImportDesc()
    public data class Global(public val type: GlobalType) : ImportDesc()
    public data class Tag(public val typeIndex: Int, public val attribute: Int) : ImportDesc()
}

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Function(
    public val typeIndex: Int,
    public val locals: List<ValType>,
    public val body: List<Instr>,
    public val encodedBodySizeBytes: Int = 0,
) {
    /** Flattened locals (for execution): declared params are not included here. */
    public val localSlots: List<ValType> get() = locals
}

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Table(
    public val type: TableType,
    public val init: List<Instr> = listOf(Instr.RefNull(type.element.heap)),
)

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Memory(
    public val type: MemoryType,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Global(
    public val type: GlobalType,
    public val init: List<Instr>,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Tag(
    public val typeIndex: Int,
    public val attribute: Int = 0,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public data class Export(
    public val name: String,
    public val desc: ExportDesc,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class ExportDesc {
    public data class Function(public val index: Int) : ExportDesc()
    public data class Table(public val index: Int) : ExportDesc()
    public data class Memory(public val index: Int) : ExportDesc()
    public data class Global(public val index: Int) : ExportDesc()
    public data class Tag(public val index: Int) : ExportDesc()
}

@io.heapy.kwasm.ExperimentalKwasmApi
public data class ElementSegment(
    public val tableIndex: Int,
    public val offset: List<Instr>?,
    public val mode: ElementMode,
    public val exprs: List<List<Instr>>,
    public val activeType: RefType? = null,
)

@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class ElementMode {
    public data class Active(public val tableIndex: Int, public val offset: List<Instr>) : ElementMode()
    public data class Passive(public val type: RefType) : ElementMode()
    public data class Declarative(public val type: RefType) : ElementMode()
}

@io.heapy.kwasm.ExperimentalKwasmApi
public class DataSegment private constructor(
    internal val rawInit: ByteArray,
    public val mode: DataMode,
) {
    public constructor(mode: DataMode, init: ByteArray) : this(init.copyOf(), mode)
    internal constructor(mode: DataMode, reader: ByteReader, size: Int) : this(reader.readBytes(size), mode)

    public val init: ByteArray get() = rawInit.copyOf()

    override fun equals(other: Any?): Boolean =
        other is DataSegment && mode == other.mode && rawInit.contentEquals(other.rawInit)

    override fun hashCode(): Int = 31 * mode.hashCode() + rawInit.contentHashCode()

    internal fun withFrozenMode(mode: DataMode): DataSegment =
        if (mode === this.mode) this else DataSegment(rawInit, mode)

    internal fun dropped(): DataSegment = DataSegment(ByteArray(0), mode)
}

@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class DataMode {
    public data class Active(public val memoryIndex: Int, public val offset: List<Instr>) : DataMode()
    public object Passive : DataMode()
}

/** Decoded payloads can share the module's private storage. Use [bytes] for a detached copy. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class CustomSection internal constructor(internal val payload: ByteReader.Slice, public val name: String) {
    public constructor(name: String, bytes: ByteArray) : this(ByteReader.Slice(bytes.copyOf(), 0, bytes.size), name)

    public val bytes: ByteArray get() = payload.bytes()

    override fun equals(other: Any?): Boolean =
        other is CustomSection && name == other.name && payload == other.payload

    override fun hashCode(): Int = 31 * name.hashCode() + payload.hashCode()
}

/**
 * Optional names indexed by their module index. Locals and labels are grouped by
 * function, fields by type. Indices preserve all 32 bits and do not imply a valid target.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public data class NameSection(
    public val moduleName: String? = null,
    public val functionNames: Map<Int, String> = emptyMap(),
    public val localNames: Map<Int, Map<Int, String>> = emptyMap(),
    public val labelNames: Map<Int, Map<Int, String>> = emptyMap(),
    public val typeNames: Map<Int, String> = emptyMap(),
    public val tableNames: Map<Int, String> = emptyMap(),
    public val memoryNames: Map<Int, String> = emptyMap(),
    public val globalNames: Map<Int, String> = emptyMap(),
    public val elementNames: Map<Int, String> = emptyMap(),
    public val dataNames: Map<Int, String> = emptyMap(),
    public val fieldNames: Map<Int, Map<Int, String>> = emptyMap(),
    public val tagNames: Map<Int, String> = emptyMap(),
)
