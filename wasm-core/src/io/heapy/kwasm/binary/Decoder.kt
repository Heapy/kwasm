package io.heapy.kwasm.binary

import io.heapy.kwasm.binary.Instr.*

/**
 * Decoder for the WebAssembly binary format.
 *
 * Supports MVP plus: sign-extension ops, non-trapping float-to-int,
 * bulk-memory/data/element rework, reference-types, multi-value,
 * extended-const expressions, GC/typed references, exception handling, and
 * SIMD and the optional proposals selected by ModuleFeatures.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
@io.heapy.kwasm.InternalKwasmApi
public class ModuleDecoder(
    private val reader: ByteReader,
    private val validationLimits: ModuleValidationLimits = ModuleValidationLimits(),
    private val features: ModuleFeatures = ModuleFeatures(),
) {

    public fun decode(): Module = decodeWithTableLimit(validationLimits.maxTableElements.toULong())

    /** Override the signed host ceiling for table64 declarations spanning the full u64 range. */
    public fun decodeWithTableLimit(maxTableElements: ULong): Module {
        val moduleStart = reader.pos
        val shareCustomBytes = reader.ownsRemainingBytes
        val moduleOffset = reader.absolutePosition
        checkModuleSize(reader.remaining, validationLimits)
        val magic = reader.readBytes(4)
        if (!magic.contentEquals(byteArrayOf(0x00, 0x61, 0x73, 0x6D))) {
            throw WasmDecodeException("invalid magic header", moduleOffset)
        }
        val version = reader.readBytes(4)
        if (!version.contentEquals(byteArrayOf(0x01, 0x00, 0x00, 0x00))) {
            throw WasmDecodeException("unsupported version ${version.joinToString()}", moduleOffset + 4)
        }

        val module = ModuleBuilder(features)
        var lastSectionRank = 0
        var sawCodeSection = false

        while (!reader.isEof()) {
            val sectionOffset = reader.absolutePosition
            val sectionId = reader.readByte().toInt() and 0xFF
            val size = reader.readSize("section $sectionId size", reader.remaining)
            val rank = sectionRank(sectionId)
            if (sectionId != 0 && rank == null) {
                throw WasmDecodeException("unknown section id $sectionId", sectionOffset)
            }
            if (rank != null && rank <= lastSectionRank) {
                throw WasmDecodeException("duplicate or out-of-order section $sectionId", sectionOffset)
            }
            if (rank != null) lastSectionRank = rank

            val sectionReader = reader.readReader(size)
            when (sectionId) {
                0 -> {
                    val name = sectionReader.readName()
                    module.customSections.add(CustomSection(sectionReader.readRemainingSlice(shareCustomBytes), name))
                }
                1 -> decodeTypeSection(module, sectionReader)
                2 -> decodeImportSection(module, sectionReader)
                3 -> decodeFunctionSection(module, sectionReader)
                4 -> decodeTableSection(module, sectionReader)
                5 -> decodeMemorySection(module, sectionReader)
                6 -> decodeGlobalSection(module, sectionReader)
                7 -> decodeExportSection(module, sectionReader)
                8 -> decodeStartSection(module, sectionReader)
                9 -> decodeElementSection(module, sectionReader)
                10 -> {
                    sawCodeSection = true
                    decodeCodeSection(module, sectionReader)
                }
                11 -> decodeDataSection(module, sectionReader)
                12 -> module.dataCount = sectionReader.readU32().toInt()
                13 -> decodeTagSection(module, sectionReader)
            }
            if (!sectionReader.isEof()) {
                sectionReader.fail("trailing bytes in section $sectionId")
            }
        }

        if (module.functions.isNotEmpty() && !sawCodeSection) {
            throw WasmDecodeException(
                "function and code section have inconsistent lengths",
                reader.absolutePosition,
            )
        }

        val declaredDataCount = module.dataCount?.toUInt()
        if (declaredDataCount != null && declaredDataCount != module.dataSegments.size.toUInt()) {
            throw WasmDecodeException(
                "data count $declaredDataCount does not match " +
                    "${module.dataSegments.size} data segments",
                reader.absolutePosition,
            )
        }

        return reader.buildModule(module, moduleStart).also {
            ModuleValidator.validate(it, validationLimits, maxTableElements, features)
        }
    }

    private fun sectionRank(sectionId: Int): Int? = when (sectionId) {
        0 -> null
        1 -> 1
        2 -> 2
        3 -> 3
        4 -> 4
        5 -> 5
        13 -> 6
        6 -> 7
        7 -> 8
        8 -> 9
        9 -> 10
        12 -> 11
        10 -> 12
        11 -> 13
        else -> null
    }

    private fun decodeTypeSection(module: ModuleBuilder, r: ByteReader) {
        val recTypeCount = r.readSize("recursive type count", r.remaining)
        checkDeclaredLimit(
            "recursion groups",
            recTypeCount.toLong(),
            validationLimits.maxRecursionGroups,
            "type section",
        )
        repeat(recTypeCount) {
            val start = module.types.size
            val groupSize = if ((r.peekByte().toInt() and 0xFF) == 0x4E) {
                r.readByte()
                r.readSize("recursive group size", r.remaining)
            } else {
                1
            }
            checkDeclaredLimit(
                "types",
                module.types.size.toLong() + groupSize.toLong(),
                validationLimits.maxTypes,
                "type section",
            )
            repeat(groupSize) { module.types.add(readSubType(r)) }
            module.recursionGroups.add(RecursionGroup(start, groupSize))
        }
    }

    private fun readSubType(r: ByteReader): DefinedType {
        val marker = r.peekByte().toInt() and 0xFF
        val isFinal: Boolean
        val supertypes: List<Int>
        if (marker == 0x50 || marker == 0x4F) {
            r.readByte()
            isFinal = marker == 0x4F
            val count = r.readSize("supertype count", r.remaining)
            supertypes = List(count) { readIndex(r) }
        } else {
            isFinal = true
            supertypes = emptyList()
        }

        val describes = if (r.peekByte().toInt() and 255 == 0x4C) {
            r.readByte()
            readIndex(r)
        } else null
        val descriptor = if (r.peekByte().toInt() and 255 == 0x4D) {
            r.readByte()
            readIndex(r)
        } else null
        val type = when (val form = r.readByte().toInt() and 0xFF) {
            0x60 -> readFuncType(r, isFinal, supertypes)
            0x5F -> {
                val count = r.readSize("struct field count", r.remaining)
                StructType(List(count) { readFieldType(r) }, isFinal, supertypes, descriptor, describes)
            }
            0x5E -> ArrayType(readFieldType(r), isFinal, supertypes)
            0x5D -> {
                val index = r.readS33()
                if (index < 0) r.fail("negative continuation function type")
                ContType(index.toInt(), isFinal, supertypes)
            }
            else -> r.fail("malformed composite type 0x${form.toString(16)}")
        }
        if ((describes != null || descriptor != null) && type !is StructType) {
            throw InvalidModule("a descriptor clause requires a struct")
        }
        return type
    }

    private fun readFuncType(
        r: ByteReader,
        isFinal: Boolean = true,
        supertypes: List<Int> = emptyList(),
    ): FuncType {
        val pCount = r.readSize("parameter count", r.remaining)
        val params = ArrayList<ValType>(pCount)
        repeat(pCount) { params.add(readValType(r)) }
        val rCount = r.readSize("result count", r.remaining)
        val results = ArrayList<ValType>(rCount)
        repeat(rCount) { results.add(readValType(r)) }
        return FuncType(params, results, isFinal, supertypes)
    }

    private fun readFieldType(r: ByteReader): FieldType {
        val storage = when (r.peekByte().toInt() and 0xFF) {
            0x78 -> {
                r.readByte()
                StorageType.I8
            }
            0x77 -> {
                r.readByte()
                StorageType.I16
            }
            else -> StorageType.Value(readValType(r))
        }
        val mutabilityOffset = r.absolutePosition
        val mutability = when (val value = r.readByte().toInt() and 0xFF) {
            0 -> Mutability.CONST
            1 -> Mutability.VAR
            else -> throw WasmDecodeException("malformed mutability $value", mutabilityOffset)
        }
        return FieldType(storage, mutability)
    }

    private fun readValType(r: ByteReader): ValType = readValTypeRaw(r)

    private fun readValTypeRaw(r: ByteReader): ValType = when (val b = r.readByte().toInt() and 0xFF) {
        0x7F -> ValType.I32
        0x7E -> ValType.I64
        0x7D -> ValType.F32
        0x7C -> ValType.F64
        0x7B -> ValType.V128
        0x70 -> FuncRefType
        0x6F -> ExternRefType
        0x64 -> RefType(readHeapType(r), nullable = false)
        0x63 -> RefType(readHeapType(r), nullable = true)
        0x6E -> AnyRefType
        0x6D -> EqRefType
        0x6C -> I31RefType
        0x6B -> StructRefType
        0x6A -> ArrayRefType
        0x69 -> ExnRefType
        0x68 -> RefType(HeapType.Cont, nullable = true)
        0x75 -> RefType(HeapType.NoCont, nullable = true)
        0x74 -> RefType(HeapType.NoExn, nullable = true)
        0x73 -> RefType(HeapType.NoFunc, nullable = true)
        0x72 -> RefType(HeapType.NoExtern, nullable = true)
        0x71 -> RefType(HeapType.None, nullable = true)
        else -> r.fail("invalid value type 0x${b.toString(16)}")
    }

    private fun readHeapType(r: ByteReader): HeapType {
        val start = r.absolutePosition
        val signed = readS33(r)
        return if (signed >= 0) {
            HeapType.Index(signed.toInt())
        } else {
            // Abstract heap types have a one-byte encoding. Only concrete indices use s33.
            if (r.absolutePosition != start + 1) throw WasmDecodeException("malformed heap type $signed", start)
            when (signed) {
                -0x0BL -> HeapType.NoCont
                -0x0CL -> HeapType.NoExn
                -0x0DL -> HeapType.NoFunc
                -0x0EL -> HeapType.NoExtern
                -0x0FL -> HeapType.None
                -0x10L -> HeapType.Func
                -0x11L -> HeapType.Extern
                -0x12L -> HeapType.Any
                -0x13L -> HeapType.Eq
                -0x14L -> HeapType.I31
                -0x15L -> HeapType.Struct
                -0x16L -> HeapType.Array
                -0x17L -> HeapType.Exn
                -0x18L -> HeapType.Cont
                -0x1EL -> HeapType.Index(readIndex(r), exact = true)
                else -> throw WasmDecodeException("malformed heap type $signed", start)
            }
        }
    }

    private fun readS33(r: ByteReader): Long {
        return r.readS33()
    }

    private fun readMemoryType(r: ByteReader, module: ModuleBuilder?): MemoryType {
        val flags = r.readByte().toInt() and 0xFF
        val limits = readLimits(r, flags and 0x08.inv())
        if (flags and 0x08 == 0) return MemoryType(limits)
        val offset = r.absolutePosition
        val exponent = r.readU32()
        if (exponent >= 64u) throw WasmDecodeException("invalid custom page size exponent $exponent", offset)
        if (module != null) module.customPageSizes = true
        else if (!features.customPageSizes) throw UnsupportedFeature("custom-page-sizes", "external type")
        return MemoryType(limits, 1uL shl exponent.toInt())
    }

    private fun readLimits(r: ByteReader, flags: Int = r.readByte().toInt() and 0xFF): Limits {
        val flagsOffset = r.absolutePosition - 1
        if ((flags and 0xF8) != 0) {
            throw WasmDecodeException("malformed limits flags 0x${flags.toString(16)}", flagsOffset)
        }
        val hasMax = (flags and 0x01) != 0
        val shared = (flags and 0x02) != 0
        if (shared && !hasMax) {
            throw WasmDecodeException("shared limits require a maximum", flagsOffset)
        }
        val hasIndexType = (flags and 0x04) != 0
        val indexType = if (hasIndexType) IndexType.I64 else IndexType.I32
        // Wasm 3.0 uses u64 for both address widths. Values outside the i32
        // semantic range are syntactically well-formed and rejected later by
        // validation, rather than being misclassified as malformed LEB128.
        val min: ULong = r.readU64()
        val max: ULong? = if (hasMax) r.readU64() else null
        return Limits(min, max, shared, indexType)
    }

    private fun readRefType(r: ByteReader): RefType = when (val b = r.readByte().toInt() and 0xFF) {
        0x70 -> FuncRefType
        0x6F -> ExternRefType
        0x6E -> AnyRefType
        0x6D -> EqRefType
        0x6C -> I31RefType
        0x6B -> StructRefType
        0x6A -> ArrayRefType
        0x69 -> ExnRefType
        0x68 -> RefType(HeapType.Cont, nullable = true)
        0x75 -> RefType(HeapType.NoCont, nullable = true)
        0x74 -> RefType(HeapType.NoExn, nullable = true)
        0x73 -> RefType(HeapType.NoFunc, nullable = true)
        0x72 -> RefType(HeapType.NoExtern, nullable = true)
        0x71 -> RefType(HeapType.None, nullable = true)
        0x64 -> RefType(readHeapType(r), nullable = false)
        0x63 -> RefType(readHeapType(r), nullable = true)
        else -> r.fail("invalid ref type 0x${b.toString(16)}")
    }

    // Indices are opaque u32 bits until validation. A later malformed instruction
    // must take precedence over a validly encoded but out-of-range index.
    private fun readIndex(r: ByteReader): Int = r.readU32().toInt()

    private fun readU32Int(r: ByteReader, description: String): Int {
        val offset = r.absolutePosition
        val value = r.readU32()
        if (value > Int.MAX_VALUE.toUInt()) {
            throw WasmDecodeException("$description $value exceeds the runtime integer range", offset)
        }
        return value.toInt()
    }

    private fun readGlobalType(r: ByteReader): GlobalType {
        val type = readValType(r)
        val mutabilityOffset = r.absolutePosition
        val mut = r.readByte().toInt() and 0xFF
        val decoded = when (mut) {
            0 -> Mutability.CONST
            1 -> Mutability.VAR
            else -> throw WasmDecodeException("malformed mutability $mut", mutabilityOffset)
        }
        return GlobalType(type, decoded)
    }

    /** Component module types embed the same type grammar as a Core section. */
    public fun readComponentGroup(maximum: Int): List<DefinedType> {
        val n = if (reader.peekByte().toInt() == 0x4e) {
            reader.readByte()
            reader.readSize("recursive group size", minOf(maximum, reader.remaining))
        } else 1
        checkDeclaredLimit("types", n.toLong(), validationLimits.maxTypes, "component")
        return List(n) { readSubType(reader) }
    }

    public fun readExternalType(r: ByteReader = reader): ImportDesc = readExternalType(r, null)

    private fun readExternalType(r: ByteReader, module: ModuleBuilder?): ImportDesc {
        val kind = r.readByte().toInt() and 0xFF
        return when (kind) {
            0x00 -> ImportDesc.Function(readIndex(r))
            0x20 -> ImportDesc.Function(readIndex(r), exact = true)
            0x01 -> ImportDesc.Table(TableType(readRefType(r), readLimits(r)))
            0x02 -> ImportDesc.Memory(readMemoryType(r, module))
            0x03 -> ImportDesc.Global(readGlobalType(r))
            0x04 -> {
                val attributeOffset = r.absolutePosition
                val attribute = r.readByte().toInt() and 0xFF
                if (attribute != 0) {
                    throw WasmDecodeException(
                        "malformed tag attribute $attribute; expected zero",
                        attributeOffset,
                    )
                }
                ImportDesc.Tag(readIndex(r), attribute)
            }
            else -> r.fail("invalid import kind $kind")
        }
    }

    private fun decodeImportSection(module: ModuleBuilder, r: ByteReader) {
        val groups = r.readSize("import count", r.remaining)
        var functions = 0L
        var globals = 0L
        fun reserve(items: Int) {
            checkDeclaredLimit("imports", module.imports.size.toLong() + items, validationLimits.maxImports, "import section")
        }
        fun account(desc: ImportDesc, items: Int) {
            when (desc) {
                is ImportDesc.Function -> {
                    functions += items
                    checkDeclaredLimit("functions", functions, validationLimits.maxFunctions, "import section")
                }
                is ImportDesc.Global -> {
                    globals += items
                    checkDeclaredLimit("globals", globals, validationLimits.maxGlobals, "import section")
                }
                else -> Unit
            }
        }
        repeat(groups) {
            val name = r.readName()
            val field = r.readName()
            val marker = if (field.isEmpty()) r.peekByte().toInt() else -1
            if (marker == 0x7f || marker == 0x7e) {
                r.readByte()
                module.compactImports = true
                val shared = if (marker == 0x7e) readExternalType(r, module) else null
                val items = r.readSize("compact import count", r.remaining)
                reserve(items)
                if (shared != null) account(shared, items)
                repeat(items) {
                    val item = r.readName()
                    val desc = shared ?: readExternalType(r, module).also { account(it, 1) }
                    module.imports.add(Import(name, item, desc))
                }
            } else {
                val desc = readExternalType(r, module)
                reserve(1)
                account(desc, 1)
                module.imports.add(Import(name, field, desc))
            }
        }
    }

    private fun decodeFunctionSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("function count", r.remaining)
        val importedFunctions = module.imports.count { it.desc is ImportDesc.Function }
        checkDeclaredLimit(
            "functions",
            importedFunctions.toLong() + count.toLong(),
            validationLimits.maxFunctions,
            "function section",
        )
        repeat(count) {
            module.functions.add(Function(readIndex(r), emptyList(), emptyList()))
        }
    }

    private fun decodeTableSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("table count", r.remaining)
        repeat(count) {
            if ((r.peekByte().toInt() and 0xFF) == 0x40) {
                r.readByte()
                val reservedOffset = r.absolutePosition
                val reserved = r.readByte().toInt() and 0xFF
                if (reserved != 0) {
                    throw WasmDecodeException(
                        "table initializer reserved byte must be zero",
                        reservedOffset,
                    )
                }
                val type = TableType(readRefType(r), readLimits(r))
                module.tables.add(Table(type, readConstantExpression(r)))
            } else {
                val type = TableType(readRefType(r), readLimits(r))
                module.tables.add(Table(type, listOf(RefNull(type.element.heap))))
            }
        }
    }

    private fun decodeMemorySection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("memory count", r.remaining)
        repeat(count) { module.memories.add(Memory(readMemoryType(r, module))) }
    }

    private fun decodeGlobalSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("global count", r.remaining)
        val importedGlobals = module.imports.count { it.desc is ImportDesc.Global }
        checkDeclaredLimit(
            "globals",
            importedGlobals.toLong() + count.toLong(),
            validationLimits.maxGlobals,
            "global section",
        )
        repeat(count) {
            val type = readGlobalType(r)
            val init = readConstantExpression(r)
            module.globals.add(Global(type, init))
        }
    }

    private fun decodeExportSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("export count", r.remaining)
        repeat(count) {
            val name = r.readName()
            val kind = r.readByte().toInt() and 0xFF
            val idx = readIndex(r)
            val desc = when (kind) {
                0x00 -> ExportDesc.Function(idx)
                0x01 -> ExportDesc.Table(idx)
                0x02 -> ExportDesc.Memory(idx)
                0x03 -> ExportDesc.Global(idx)
                0x04 -> ExportDesc.Tag(idx)
                else -> r.fail("invalid export kind $kind")
            }
            module.exports.add(Export(name, desc))
        }
    }

    private fun decodeStartSection(module: ModuleBuilder, r: ByteReader) {
        module.startFunction = readIndex(r)
    }

    @Suppress("unused")
    private fun setStartUnused() = Unit

    private fun decodeElementSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("element segment count", r.remaining)
        repeat(count) {
            val flags = readU32Int(r, "element flags")
            if (flags !in 0..7) r.fail("invalid element flags $flags")

            val expressions = (flags and 0b100) != 0
            val modeBits = flags and 0b011
            val tableIndex: Int =
                if (modeBits == 2) readIndex(r) else if (modeBits == 0) 0 else -1
            val offset: List<Instr>? =
                if (modeBits == 0 || modeBits == 2) readConstantExpression(r) else null
            val activeType: RefType = when {
                expressions && flags in 5..7 -> readRefType(r)
                !expressions -> readElementKindIfPresent(r, flags)
                else -> FuncRefType
            }
            val exprs: MutableList<List<Instr>> = mutableListOf()
            val elementCount = r.readSize("element count", r.remaining)
            if (expressions) {
                repeat(elementCount) { exprs.add(readConstantExpression(r)) }
            } else {
                repeat(elementCount) { exprs.add(listOf(RefFunc(readIndex(r)))) }
            }

            val mode = when (modeBits) {
                0, 2 -> ElementMode.Active(tableIndex, offset!!)
                1 -> ElementMode.Passive(activeType)
                3 -> ElementMode.Declarative(activeType)
                else -> error("unreachable")
            }
            module.elementSegments.add(ElementSegment(tableIndex, offset, mode, exprs, activeType))
        }
    }

    private fun readElementKindIfPresent(r: ByteReader, flags: Int): RefType {
        if (flags in 1..3) {
            val kind = r.readByte().toInt() and 0xFF
            if (kind != 0x00) r.fail("invalid element kind 0x${kind.toString(16)}")
        }
        // Legacy function-index element segments contain ref.func values and
        // therefore carry the non-null function reference type.
        return RefType(HeapType.Func, nullable = false)
    }

    private fun decodeCodeSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("code body count", r.remaining)
        if (count != module.functions.size) {
            r.fail("code section count ($count) != function section count (${module.functions.size})")
        }
        repeat(count) { i ->
            val bodySize = r.readSize("function body size", r.remaining)
            checkDeclaredLimit(
                "function body size",
                bodySize.toLong(),
                validationLimits.maxFunctionBodySizeBytes,
                "function $i",
            )
            val bodyReader = r.readReader(bodySize)
            val localGroups = bodyReader.readSize("local group count", bodyReader.remaining)
            val locals = ArrayList<ValType>()
            var localCount = 0L
            val localCountOffset = bodyReader.absolutePosition
            val localLimit = minOf(validationLimits.maxLocalsPerFunction, Int.MAX_VALUE.toLong())
            var localLimitExceeded = false
            repeat(localGroups) {
                val n = bodyReader.readU32()
                localCount += n.toLong()
                val t = readValType(bodyReader)
                if (!localLimitExceeded && localCount <= localLimit) {
                    repeat(n.toInt()) { locals.add(t) }
                } else {
                    // Keep reading the compact local declarations so a sum
                    // beyond the binary grammar's u32 maximum is reported as
                    // malformed, rather than being hidden by a host ceiling.
                    localLimitExceeded = true
                }
            }
            if (localCount > UInt.MAX_VALUE.toLong()) {
                throw WasmDecodeException("too many locals", localCountOffset)
            }
            if (localLimitExceeded) {
                throw LimitExceeded(
                    limit = "locals per function",
                    actual = localCount,
                    maximum = localLimit,
                    location = "function $i",
                )
            }
            val body = readUntilEnd(bodyReader, allowDataIndices = module.dataCount != null)
            if (!bodyReader.isEof()) bodyReader.fail("trailing bytes in function body")
            module.functions[i] = module.functions[i].copy(
                locals = locals,
                body = body,
                encodedBodySizeBytes = bodySize,
            )
        }
    }

    private fun decodeDataSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("data segment count", r.remaining)
        repeat(count) {
            val flags = readU32Int(r, "data flags")
            val mode = when (flags) {
                0 -> DataMode.Active(0, readConstantExpression(r))
                1 -> DataMode.Passive
                2 -> DataMode.Active(readIndex(r), readConstantExpression(r))
                else -> r.fail("invalid data flags $flags")
            }
            val len = r.readSize("data segment size", r.remaining)
            module.dataSegments.add(DataSegment(mode, r, len))
        }
    }

    private fun decodeTagSection(module: ModuleBuilder, r: ByteReader) {
        val count = r.readSize("tag count", r.remaining)
        repeat(count) {
            val attributeOffset = r.absolutePosition
            val attribute = r.readByte().toInt() and 0xFF
            if (attribute != 0) {
                throw WasmDecodeException(
                    "malformed tag attribute $attribute; expected zero",
                    attributeOffset,
                )
            }
            val typeIndex = readIndex(r)
            module.tags.add(Tag(typeIndex, attribute))
        }
    }

    // ---- constant expressions ----

    /**
     * Constant expressions use the normal binary instruction grammar. The
     * much smaller admissible instruction set is a validation rule, so an
     * otherwise well-formed `nop` here is invalid, not malformed.
     */
    private fun readConstantExpression(r: ByteReader): List<Instr> = readUntilEnd(r)

    // ---- instruction sequences ----

    private fun readInstr(r: ByteReader, op: Int, allowDataIndices: Boolean): Instr = when (op) {
        in 0x00..0x1F -> readControlOrParametric(r, op)
        in 0x20..0x26 -> readIndexed(r, op)
        in 0x28..0x40 -> readMemoryInstr(r, op)
        0x41 -> I32Const(r.readS32())
        0x42 -> I64Const(r.readS64())
        0x43 -> F32Const(r.readF32())
        0x44 -> F64Const(r.readF64())

        in 0x45..0xC4 -> Numeric(op)
        in 0xD0..0xD6 -> readReferenceInstr(r, op)
        0xE0 -> ContNew(readIndex(r))
        0xE1 -> ContBind(readIndex(r), readIndex(r))
        0xE2 -> Suspend(readIndex(r))
        in 0xE3..0xE5 -> {
            val type = readIndex(r)
            val tag = if (op == 0xE4) readIndex(r) else null
            val handlers = List(r.readSize("resume handlers", r.remaining / 2)) {
                when (r.readByte().toInt()) {
                    0 -> On(readIndex(r), readIndex(r))
                    1 -> On(readIndex(r), null)
                    else -> r.fail("malformed resume handler")
                }
            }
            Resume(type, handlers, tag, op == 0xE5)
        }
        0xE6 -> Switch(readIndex(r), readIndex(r))
        0xFC -> readFcInstr(r, allowDataIndices)
        0xFB -> readGcInstr(r, allowDataIndices)
        0xFD -> readSimdInstr(r)
        0xFE -> readThreadsInstr(r)
        else -> r.fail("unknown opcode 0x${op.toString(16)}")
    }

    private fun readControlOrParametric(r: ByteReader, op: Int): Instr = when (op) {
        0x00 -> Unreachable
        0x01 -> Nop
        0x08 -> Throw(readIndex(r))
        0x09 -> Rethrow(readIndex(r))
        0x0A -> ThrowRef
        0x0C -> Br(readIndex(r))
        0x0D -> BrIf(readIndex(r))
        0x0E -> {
            val n = r.readSize("br_table target count", r.remaining)
            val targets = IntArray(n) { readIndex(r) }
            val def = readIndex(r)
            BrTable(targets, def)
        }
        0x0F -> Return
        0x10 -> Call(readIndex(r))
        0x11 -> CallIndirect(readIndex(r), readIndex(r))
        0x12 -> Call(readIndex(r), tail = true)
        0x13 -> CallIndirect(readIndex(r), readIndex(r), tail = true)
        0x14 -> CallRef(readIndex(r))
        0x15 -> CallRef(readIndex(r), tail = true)

        0x1A -> Drop()
        0x1B -> Select
        0x1C -> {
            val n = r.readSize("typed select result count", r.remaining)
            val types = ArrayList<ValType>(n)
            repeat(n) { types.add(readValType(r)) }
            SelectT(types)
        }
        else -> r.fail("unknown opcode 0x${op.toString(16)}")
    }

    private fun readIndexed(r: ByteReader, op: Int): Instr = when (op) {
        0x20 -> LocalGet(readIndex(r))
        0x21 -> LocalSet(readIndex(r))
        0x22 -> LocalTee(readIndex(r))
        0x23 -> GlobalGet(readIndex(r))
        0x24 -> GlobalSet(readIndex(r))
        0x25 -> TableGet(readIndex(r))
        0x26 -> TableSet(readIndex(r))
        else -> error("invalid indexed opcode $op")
    }

    private fun readMemoryInstr(r: ByteReader, op: Int): Instr = when (op) {
        in 0x28..0x3E -> {
            val mem = readMemArg(r, allowArray = true)
            when {
                mem.arrayType != null -> ArrayAccess(op, mem.arrayType, mem.align, mem.offset.toUInt())
                op <= 0x35 -> Load(op, mem.align, mem.offset, mem.memoryIndex)
                else -> Store(op, mem.align, mem.offset, mem.memoryIndex)
            }
        }
        0x3F -> MemorySize(readIndex(r))
        0x40 -> MemoryGrow(readIndex(r))
        else -> error("invalid memory opcode $op")
    }

    private fun readReferenceInstr(r: ByteReader, op: Int): Instr = when (op) {
        0xD0 -> RefNull(readHeapType(r))
        0xD1 -> RefIsNull
        0xD2 -> RefFunc(readIndex(r))
        0xD3 -> RefEq
        0xD4 -> RefAsNonNull
        0xD5 -> BrOnNull(readIndex(r))
        0xD6 -> BrOnNonNull(readIndex(r))
        else -> error("invalid reference opcode $op")
    }

    private fun readCatchClause(r: ByteReader): CatchClause = when (
        val kind = r.readByte().toInt() and 0xFF
    ) {
        0 -> CatchClause.Tagged(
            tagIndex = readIndex(r),
            depth = readIndex(r),
            withReference = false,
        )
        1 -> CatchClause.Tagged(
            tagIndex = readIndex(r),
            depth = readIndex(r),
            withReference = true,
        )
        2 -> CatchClause.All(
            depth = readIndex(r),
            withReference = false,
        )
        3 -> CatchClause.All(
            depth = readIndex(r),
            withReference = true,
        )
        else -> r.fail("malformed catch clause kind $kind")
    }

    private fun readUntilEnd(r: ByteReader, allowDataIndices: Boolean = true): List<Instr> {
        val root = RootInstructionFrame()
        val frames = ArrayDeque<InstructionFrame>()
        frames.addLast(root)

        fun activeBody(): MutableList<Instr> = frames.last().activeBody()

        fun push(frame: InstructionFrame) {
            val depth = frames.size.toLong()
            if (depth > validationLimits.maxControlNesting) {
                throw LimitExceeded(
                    limit = "control nesting",
                    actual = depth,
                    maximum = validationLimits.maxControlNesting,
                    location = "binary instruction sequence",
                )
            }
            frames.addLast(frame)
        }

        fun complete(frame: InstructionFrame): Instr = when (frame) {
            is BlockInstructionFrame -> when (frame.opcode) {
                0x02 -> Block(frame.blockType, frame.body)
                0x03 -> Loop(frame.blockType, frame.body)
                else -> error("unknown block frame opcode ${frame.opcode}")
            }
            is IfInstructionFrame ->
                If(frame.blockType, frame.thenBody, frame.elseBody)
            is TryTableInstructionFrame ->
                TryTable(frame.blockType, frame.catches, frame.body)
            is LegacyTryInstructionFrame ->
                LegacyTry(
                    frame.blockType,
                    frame.body,
                    frame.catches.map { LegacyCatch(it.tagIndex, it.body) },
                    frame.catchAll,
                    frame.delegateDepth,
                )
            is RootInstructionFrame ->
                error("the root instruction frame cannot become an instruction")
        }

        while (true) {
            when (val opcode = r.readByte().toInt() and 0xFF) {
                0x02, 0x03 -> {
                    push(BlockInstructionFrame(opcode, readBlockType(r)))
                }
                0x04 -> {
                    push(IfInstructionFrame(readBlockType(r)))
                }
                0x06 -> {
                    push(LegacyTryInstructionFrame(readBlockType(r)))
                }
                0x1F -> {
                    val blockType = readBlockType(r)
                    val catchCount = r.readSize("catch clause count", r.remaining)
                    val catches = List(catchCount) { readCatchClause(r) }
                    push(TryTableInstructionFrame(blockType, catches))
                }
                0x05 -> {
                    val frame = frames.lastOrNull() as? IfInstructionFrame
                        ?: r.fail("misplaced else opcode")
                    if (frame.inElse) r.fail("duplicate else opcode")
                    frame.inElse = true
                }
                0x07 -> {
                    val frame = frames.lastOrNull() as? LegacyTryInstructionFrame
                        ?: r.fail("misplaced legacy catch opcode")
                    if (frame.catchAll != null || frame.delegateDepth != null) {
                        r.fail("legacy catch after terminal handler")
                    }
                    frame.currentCatch = LegacyCatchInstructionFrame(
                        readIndex(r),
                    ).also(frame.catches::add)
                }
                0x19 -> {
                    val frame = frames.lastOrNull() as? LegacyTryInstructionFrame
                        ?: r.fail("misplaced legacy catch_all opcode")
                    if (frame.catchAll != null || frame.delegateDepth != null) {
                        r.fail("duplicate legacy catch_all/delegate")
                    }
                    frame.currentCatch = null
                    frame.catchAll = mutableListOf()
                }
                0x18 -> {
                    val frame = frames.lastOrNull() as? LegacyTryInstructionFrame
                        ?: r.fail("misplaced legacy delegate opcode")
                    if (
                        frame.catches.isNotEmpty() ||
                        frame.catchAll != null ||
                        frame.delegateDepth != null
                    ) {
                        r.fail("legacy delegate cannot follow catch clauses")
                    }
                    frame.delegateDepth = readIndex(r)
                    frames.removeLast()
                    activeBody().add(complete(frame))
                }
                0x0B -> {
                    if (frames.size == 1) return root.body
                    val frame = frames.removeLast()
                    activeBody().add(complete(frame))
                }
                else -> activeBody().add(readInstr(r, opcode, allowDataIndices))
            }
        }
    }

    private sealed interface InstructionFrame {
        fun activeBody(): MutableList<Instr>
    }

    private class RootInstructionFrame(
        val body: MutableList<Instr> = mutableListOf(),
    ) : InstructionFrame {
        override fun activeBody(): MutableList<Instr> = body
    }

    private class BlockInstructionFrame(
        val opcode: Int,
        val blockType: BlockType,
        val body: MutableList<Instr> = mutableListOf(),
    ) : InstructionFrame {
        override fun activeBody(): MutableList<Instr> = body
    }

    private class IfInstructionFrame(
        val blockType: BlockType,
        val thenBody: MutableList<Instr> = mutableListOf(),
        val elseBody: MutableList<Instr> = mutableListOf(),
        var inElse: Boolean = false,
    ) : InstructionFrame {
        override fun activeBody(): MutableList<Instr> =
            if (inElse) elseBody else thenBody
    }

    private class TryTableInstructionFrame(
        val blockType: BlockType,
        val catches: List<CatchClause>,
        val body: MutableList<Instr> = mutableListOf(),
    ) : InstructionFrame {
        override fun activeBody(): MutableList<Instr> = body
    }

    private class LegacyCatchInstructionFrame(
        val tagIndex: Int,
        val body: MutableList<Instr> = mutableListOf(),
    )

    private class LegacyTryInstructionFrame(
        val blockType: BlockType,
        val body: MutableList<Instr> = mutableListOf(),
        val catches: MutableList<LegacyCatchInstructionFrame> = mutableListOf(),
        var currentCatch: LegacyCatchInstructionFrame? = null,
        var catchAll: MutableList<Instr>? = null,
        var delegateDepth: Int? = null,
    ) : InstructionFrame {
        override fun activeBody(): MutableList<Instr> =
            catchAll ?: currentCatch?.body ?: body
    }

    private fun readBlockType(r: ByteReader): BlockType {
        val b = r.peekByte().toInt() and 0xFF
        return when {
            b == 0x40 -> { r.readByte(); BlockType.Empty }
            b in VALUE_TYPE_PREFIXES -> BlockType.Single(readValType(r))
            else -> {
                val idx = readS33(r)
                if (idx < 0) r.fail("malformed block type index $idx")
                BlockType.TypeIndex(idx.toInt())
            }
        }
    }

    // The data count section precedes code. Check uses as their immediates are
    // decoded, including nested bodies, without walking every function again.
    // Constant expressions outside code have their own validation rules.
    private fun readDataIndex(r: ByteReader, allowDataIndices: Boolean): Int {
        val offset = r.absolutePosition
        val index = r.readU32()
        if (!allowDataIndices) {
            throw WasmDecodeException("data count section is required by data-index instructions", offset)
        }
        return index.toInt()
    }

    private fun readGcInstr(r: ByteReader, allowDataIndices: Boolean): Instr {
        val subOpcodeOffset = r.absolutePosition
        val sub = readU32Int(r, "GC opcode")
        fun index(): Int = readIndex(r)
        return when (sub) {
            0, 1 -> StructNew(index(), defaults = sub == 1)
            2 -> StructGet(index(), index())
            3 -> StructGet(index(), index(), PackedExtension.Signed)
            4 -> StructGet(index(), index(), PackedExtension.Unsigned)
            5 -> StructSet(index(), index())
            6, 7 -> ArrayNew(index(), defaults = sub == 7)
            8 -> ArrayNewFixed(index(), r.readU32())
            9 -> ArrayNewData(index(), readDataIndex(r, allowDataIndices))
            10 -> ArrayNewElem(index(), index())
            11 -> ArrayGet(index())
            12 -> ArrayGet(index(), PackedExtension.Signed)
            13 -> ArrayGet(index(), PackedExtension.Unsigned)
            14 -> ArraySet(index())
            15 -> ArrayLen
            16 -> ArrayFill(index())
            17 -> ArrayCopy(index(), index())
            18 -> ArrayInitData(index(), readDataIndex(r, allowDataIndices))
            19 -> ArrayInitElem(index(), index())
            20, 21 -> RefTest(RefType(readHeapType(r), nullable = sub == 21))
            22, 23 -> RefCast(RefType(readHeapType(r), nullable = sub == 23))
            32, 33 -> StructNew(index(), defaults = sub == 33, descriptor = true)
            34 -> RefGetDesc(index())
            35, 36 -> RefCast(RefType(readHeapType(r), nullable = sub == 36), descriptor = true)
            24, 25, 37, 38 -> {
                val flagsOffset = r.absolutePosition
                val flags = r.readByte().toInt() and 0xFF
                if ((flags and 0xFC) != 0) {
                    throw WasmDecodeException(
                        "malformed br_on_cast flags 0x${flags.toString(16)}",
                        flagsOffset,
                    )
                }
                val depth = readIndex(r)
                val source = RefType(readHeapType(r), nullable = (flags and 1) != 0)
                val target = RefType(readHeapType(r), nullable = (flags and 2) != 0)
                BrOnCast(depth, source, target, onFailure = sub == 25 || sub == 38, descriptor = sub >= 37)
            }
            26 -> AnyConvertExtern
            27 -> ExternConvertAny
            28 -> RefI31
            29 -> I31GetS
            30 -> I31GetU
            else -> throw WasmDecodeException("invalid GC opcode $sub", subOpcodeOffset)
        }
    }

    private fun readFcInstr(r: ByteReader, allowDataIndices: Boolean): Instr {
        val sub = readU32Int(r, "FC opcode")
        return when (sub) {
            in 0..7, in 0x80..0xbb -> Numeric(sub shl 8 or 0xFC)
            8 -> {
                val dataIndex = readDataIndex(r, allowDataIndices)
                val memoryIndex = readIndex(r)
                MemoryInit(dataIndex, memoryIndex)
            }
            9 -> DataDrop(readDataIndex(r, allowDataIndices))
            10 -> {
                val destination = readIndex(r)
                val source = readIndex(r)
                MemoryCopy(destination, source)
            }
            11 -> MemoryFill(readIndex(r))
            12 -> {
                val elementIndex = readIndex(r)
                val tableIndex = readIndex(r)
                TableInit(elementIndex, tableIndex)
            }
            13 -> ElementDrop(readIndex(r))
            14 -> TableCopy(
                readIndex(r),
                readIndex(r),
            )
            15 -> TableGrow(readIndex(r))
            16 -> TableSize(readIndex(r))
            17 -> TableFill(readIndex(r))
            0x30, 0x31 -> {
                val mem = readMemArg(r)
                if (sub == 0x30) Load(0x30_FC, mem.align, mem.offset, mem.memoryIndex)
                else Store(0x31_FC, mem.align, mem.offset, mem.memoryIndex)
            }
            else -> WideArithmetic.fromCode(sub) ?: r.fail("invalid FC opcode $sub")
        }
    }

    private data class DecodedMemArg(
        val align: Int,
        val offset: ULong,
        val memoryIndex: Int,
        val arrayType: Int? = null,
        val order: AtomicOrder? = null,
    )

    private fun readMemArg(
        r: ByteReader,
        allowArray: Boolean = false,
        atomic: AtomicOperator? = null,
    ): DecodedMemArg {
        val flagsOffset = r.absolutePosition
        val flags = r.readU32()
        if (flags >= 0x80u) {
            throw WasmDecodeException("malformed memory argument flags $flags", flagsOffset)
        }
        val array = features.multibyteArrayAccess && flags and 0x20u != 0u
        val ordered = features.acquireReleaseAtomics && flags and 0x10u != 0u
        if (array && ((!allowArray && atomic == null) || flags and 0x40u != 0u ||
                (!ordered && flags and 0x10u != 0u))) {
            throw WasmDecodeException("malformed array memory argument flags $flags", flagsOffset)
        }
        if (ordered && atomic?.acceptsOrder != true) {
            throw WasmDecodeException("unexpected memory ordering", flagsOffset)
        }
        val type = if (array) readIndex(r) else null
        val memory = if (flags and 0x40u != 0u) readIndex(r) else 0
        val order = if (ordered) readOrder(r, checkNotNull(atomic)) else null
        val mask = (if (array) 0x0f else if (ordered) 0x2f else 0x3f).toUInt()
        val offset = if (array) r.readU32().toULong() else r.readU64()
        return DecodedMemArg((flags and mask).toInt(), offset, memory, type, order)
    }

    private fun readOrder(r: ByteReader, op: AtomicOperator): AtomicOrder {
        val offset = r.absolutePosition
        return when (r.readByte().toInt() and 0xff) {
            0 -> AtomicOrder.SequentiallyConsistent
            op.acquireReleaseByte -> AtomicOrder.AcquireRelease
            else -> throw WasmDecodeException("invalid ordering for $op", offset)
        }
    }

    private fun readSimdInstr(r: ByteReader): Instr {
        val sub = readU32Int(r, "SIMD opcode")
        val op = SimdOperator.fromCode(sub) ?: r.fail("invalid SIMD opcode $sub")
        fun lane(): Int = r.readByte().toInt() and 0xff
        return when (op.immediate) {
            SimdImmediate.NONE -> checkNotNull(op.plain)
            SimdImmediate.CONSTANT -> Simd.Constant(r.readI64Le(), r.readI64Le())
            SimdImmediate.SHUFFLE -> Simd.Shuffle(r.readI64Le(), r.readI64Le())
            SimdImmediate.LANE -> Simd.Lane(op, lane())
            SimdImmediate.MEMORY, SimdImmediate.MEMORY_LANE -> {
                val mem = readMemArg(r, allowArray = true)
                val index = if (op.laneCount == 0) -1 else lane()
                if (mem.arrayType == null) Simd.Memory(op, mem.memoryIndex, mem.align, mem.offset, index)
                else ArrayAccess((sub shl 8) or 0xfd, mem.arrayType, mem.align, mem.offset.toUInt(), index)
            }
        }
    }

    private fun readThreadsInstr(r: ByteReader): Instr {
        val code = readU32Int(r, "atomic opcode")
        val op = AtomicOperator.fromCode(code) ?: r.fail("invalid atomic opcode $code")
        if (op.kind == AtomicKind.PAUSE) return Atomic(op)
        if (op.kind == AtomicKind.FENCE) {
            val order = readOrder(r, op)
            if (order == AtomicOrder.SequentiallyConsistent) return Atomic(op)
            if (!features.acquireReleaseAtomics) r.fail("atomic.fence reserved byte must be zero")
            return Atomic(op, explicitOrder = order)
        }
        val mem = readMemArg(r, atomic = op)
        return Atomic(op, mem.memoryIndex, mem.align, mem.offset, mem.order, mem.arrayType)
    }

    private fun checkDeclaredLimit(
        name: String,
        actual: Long,
        maximum: Long,
        location: String,
    ) {
        if (actual > maximum) {
            throw LimitExceeded(name, actual, maximum, location)
        }
    }

    public companion object {
        private val VALUE_TYPE_PREFIXES: Set<Int> = setOf(
            0x7F,
            0x7E,
            0x7D,
            0x7C,
            0x7B,
            0x75,
            0x74,
            0x73,
            0x72,
            0x71,
            0x70,
            0x6F,
            0x6E,
            0x6D,
            0x6C,
            0x6B,
            0x6A,
            0x69,
            0x68,
            0x64,
            0x63,
        )


        public fun decode(
            bytes: ByteArray,
            validationLimits: ModuleValidationLimits = ModuleValidationLimits(),
            features: ModuleFeatures = ModuleFeatures(),
        ): Module {
            // Reject oversized caller input before the reader takes its private copy.
            checkModuleSize(bytes.size, validationLimits)
            return ModuleDecoder(ByteReader(bytes), validationLimits, features).decode()
        }

        private fun checkModuleSize(size: Int, limits: ModuleValidationLimits) {
            if (size.toLong() > limits.maxModuleSizeBytes) {
                throw LimitExceeded(
                    limit = "module size",
                    actual = size.toLong(),
                    maximum = limits.maxModuleSizeBytes,
                    location = "binary input",
                )
            }
        }
    }
}
