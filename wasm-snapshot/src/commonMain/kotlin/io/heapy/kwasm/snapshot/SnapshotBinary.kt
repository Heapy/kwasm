package io.heapy.kwasm.snapshot

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.ExecutionLimits
import io.heapy.kwasm.FuelExhaustionPolicy
import io.heapy.kwasm.GcHeapCost
import io.heapy.kwasm.GcObject
import io.heapy.kwasm.GraphStorage
import io.heapy.kwasm.GuestContinuation
import io.heapy.kwasm.GuestException
import io.heapy.kwasm.GuestHeapNode
import io.heapy.kwasm.ImportAliases
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InternalKwasmApi
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.RuntimeBodyBranch
import io.heapy.kwasm.RuntimeBodyPathBuilder
import io.heapy.kwasm.RuntimeBodyStep
import io.heapy.kwasm.RuntimeContinuationSnapshot
import io.heapy.kwasm.RuntimeControlSnapshot
import io.heapy.kwasm.RuntimeFrameSnapshot
import io.heapy.kwasm.RuntimeHostSnapshot
import io.heapy.kwasm.RuntimeInstanceSnapshot
import io.heapy.kwasm.RuntimeMemoryRun
import io.heapy.kwasm.RuntimeMemorySnapshot
import io.heapy.kwasm.RuntimePendingImportSnapshot
import io.heapy.kwasm.RuntimeStoreSnapshot
import io.heapy.kwasm.RuntimeTableSnapshot
import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException
import io.heapy.kwasm.StorageAllowance
import io.heapy.kwasm.Store
import io.heapy.kwasm.StructObject
import io.heapy.kwasm.TagInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.WASM_RUNTIME_VERSION
import io.heapy.kwasm.binary.ArrayType
import io.heapy.kwasm.binary.ContType
import io.heapy.kwasm.binary.ControlKind
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.StructType
import io.heapy.kwasm.externalizeAny
import io.heapy.kwasm.externalizedGuestOrNull
import io.heapy.kwasm.numericWidth

private fun String.snapshotUtf8(label: String): ByteArray = try {
    encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    throw SnapshotStateException("$label cannot be encoded as UTF-8")
}

internal object SnapshotBinary {
    private val magic = byteArrayOf(
        'K'.code.toByte(),
        'W'.code.toByte(),
        'A'.code.toByte(),
        'S'.code.toByte(),
        'M'.code.toByte(),
        'S'.code.toByte(),
        '\r'.code.toByte(),
        '\n'.code.toByte(),
    )

    private val FLAG_CANONICAL_NANS: ULong = 1uL
    private val FLAG_PENDING_IMPORT: ULong = 1uL shl 1
    private val FLAG_EXECUTION_STACKS: ULong = 1uL shl 2
    private val FLAG_EXTERN_REFS: ULong = 1uL shl 3
    private val FLAG_HEAP_GRAPH: ULong = 1uL shl 4
    private val FLAG_HOST_EXTERN_REFS: ULong = 1uL shl 5
    private val FLAG_CONVERTED_REFS: ULong = 1uL shl 6
    private val FLAG_CAUGHT_EXCEPTIONS: ULong = 1uL shl 7
    private val FLAG_HOST_STATE: ULong = 1uL shl 8
    private val FLAG_EXTERNALIZED_GUEST_REFS: ULong = 1uL shl 9
    private val FLAG_ELEMENT_VALUES: ULong = 1uL shl 10
    private val FLAG_HOST_RETURN: ULong = 1uL shl 11
    private val FLAG_SPARSE_MEMORY: ULong = 1uL shl 12
    private val KNOWN_FLAGS: ULong =
        FLAG_CANONICAL_NANS or FLAG_PENDING_IMPORT or FLAG_EXECUTION_STACKS or
            FLAG_EXTERN_REFS or FLAG_HEAP_GRAPH or FLAG_HOST_EXTERN_REFS or
            FLAG_CONVERTED_REFS or FLAG_CAUGHT_EXCEPTIONS or FLAG_HOST_STATE or
            FLAG_EXTERNALIZED_GUEST_REFS or FLAG_ELEMENT_VALUES or FLAG_HOST_RETURN or FLAG_SPARSE_MEMORY

    private const val SECTION_CONFIGURATION = 1
    private const val SECTION_MEMORIES = 2
    private const val SECTION_TABLES = 3
    private const val SECTION_GLOBALS = 4
    private const val SECTION_VALUE_STACK = 5
    private const val SECTION_FRAMES = 6
    private const val SECTION_PENDING_IMPORT = 7
    private const val SECTION_SEGMENTS = 8
    private const val SECTION_HEAP_GRAPH = 9
    private const val SECTION_CAUGHT_EXCEPTIONS = 10
    private const val SECTION_HOST_STATE = 11
    private const val REQUIRED_SECTION_COUNT = 8

    class Destination(
        val bytes: ByteArray? = null,
        val offset: Int = 0,
        val write: ((ByteArray, Int, Int) -> Unit)? = null,
    ) {
        var written: Long = 0
    }

    internal class ImageOffsets(val memories: IntArray, val globals: IntArray)

    fun encode(
        instance: Instance,
        store: Store,
        state: RuntimeStoreSnapshot,
        hooks: SnapshotHooks?,
        limits: SnapshotLimits,
        preCapturedHostStates: List<RuntimeHostSnapshot>? = null,
        directMemories: List<MemoryInstance>? = null,
        destination: Destination? = null,
        component: ComponentHeap? = null,
        image: ImageOffsets? = null,
    ): ByteArray {
        validateEncodeLimits(state, directMemories, limits, store.config.limits)
        val externs = ExternEncoder(hooks, limits)
        val graph = SnapshotGraphEncoder(instance, externs, limits, component)
        graph.scan(state)
        externs.throwIfMissing()

        var flags = FLAG_CANONICAL_NANS
        val sparse = directMemories?.any { it.byteSize > MemoryInstance.MAX_CONTIGUOUS_BYTES }
            ?: state.instance.memories.any { it.runs != null }
        if (sparse) flags = flags or FLAG_SPARSE_MEMORY
        if (state.hostCall != null) flags = flags or FLAG_HOST_RETURN
        if (state.pendingImport != null) flags = flags or FLAG_PENDING_IMPORT
        if (state.frames.isNotEmpty() || state.valueStack().isNotEmpty()) {
            flags = flags or FLAG_EXECUTION_STACKS
        }
        if (externs.hasExternRefs) flags = flags or FLAG_EXTERN_REFS
        if (graph.nodeCount > 0) flags = flags or FLAG_HEAP_GRAPH
        if (externs.hasHostExternRefs) flags = flags or FLAG_HOST_EXTERN_REFS
        if (graph.hasConvertedRefs) flags = flags or FLAG_CONVERTED_REFS
        val policy = store.config.limits
        if (state.instance.elementValues.isNotEmpty()) flags = flags or FLAG_ELEMENT_VALUES
        if (graph.hasExternalizedGuestRefs) flags = flags or FLAG_EXTERNALIZED_GUEST_REFS
        val hasCaughtExceptions = state.frames.any { frame ->
            frame.controls.any { it.caughtException != null }
        }
        if (hasCaughtExceptions) flags = flags or FLAG_CAUGHT_EXCEPTIONS
        val otherSections = REQUIRED_SECTION_COUNT +
            (if (graph.nodeCount > 0) 1 else 0) +
            (if (hasCaughtExceptions) 1 else 0)
        checkSectionCount(otherSections, limits)

        val maximum = if (destination?.write == null) minOf(Int.MAX_VALUE.toLong(), limits.maxSnapshotBytes)
            else limits.maxSnapshotBytes
        val writer = SnapshotWriter(maximum, limits.maxSectionBytes)
        writer.bytes(magic)
        writer.u16(KwasmSnapshot.FORMAT_VERSION)
        val flagsOffset = writer.mark()
        writer.u64(flags)
        writer.utf8U16(WASM_RUNTIME_VERSION, limits.maxRuntimeVersionBytes, "runtime version")
        writer.bytes(instance.module.encodedSha256())
        val countOffset = writer.mark()
        writer.u16(otherSections)

        writer.section(SECTION_CONFIGURATION) {
            u32(policy.maxFrames)
            u32(policy.maxValueStackSlots)
            u32(policy.maxGcArrayElements)
            u32(policy.maxLocalStackSlots)
            i64(policy.maxGcHeapBytes)
            i64(policy.maxMemoryBytes)
            i64(policy.maxTableElements)
            u32(store.config.checkpointInterval)
            u8(if (store.config.fuelEnabled) 1 else 0)
            u8(
                when (store.config.fuelExhaustionPolicy) {
                    FuelExhaustionPolicy.Trap -> 0
                    FuelExhaustionPolicy.Suspend -> 1
                },
            )
            u16(0)
            i64(state.fuel)
            u32(state.instructionsUntilCheckpoint)
            with(state.instance.aliases) {
                writeAliases(memories)
                writeAliases(tables)
                writeAliases(globals)
                writeAliases(tags)
            }
        }
        writer.section(SECTION_MEMORIES) {
            val count = directMemories?.size ?: state.instance.memories.size
            u32(count)
            var remainingRuns = limits.maxMemoryRuns
            repeat(count) { index ->
                val live = directMemories?.get(index)
                if (live != null && live.byteSize <= MemoryInstance.MAX_CONTIGUOUS_BYTES) {
                    bytePayload(live.byteSize.toInt()) { output, offset, start, length ->
                        live.loadInto(start.toLong(), output, offset, length)
                    }
                    if (image != null) image.memories[index] = absolutePosition() - live.byteSize.toInt()
                    return@repeat
                }
                require(image == null) { "a fixed image requires contiguous live memories" }
                val memory = live?.snapshotMemory() ?: state.instance.memories[index]
                val runs = memory.runs
                if (runs == null) {
                    bytePayload(memory.size, memory::copyInto)
                    return@repeat
                }
                if (runs.size > remainingRuns) throw SnapshotStateException("memory run count exceeds limit")
                remainingRuns -= runs.size
                i64(memory.byteSize)
                u32(runs.size)
                for (run in runs) {
                    i64(run.first)
                    i64(run.count)
                    u8(run.fill.toInt() and 255)
                    run.data?.let { rawPayload(it.size, it::copyInto) }
                }
            }
        }
        writer.section(SECTION_TABLES) {
            u32(state.instance.tables.size)
            state.instance.tables.forEachIndexed { tableIndex, table ->
                values(table.values(), "table $tableIndex element", externs, graph)
            }
        }
        writer.section(SECTION_GLOBALS) {
            val globals = state.instance.globals()
            if (image == null) values(globals, "global", externs, graph)
            else {
                u32(globals.size)
                globals.forEachIndexed { index, v ->
                    value(v, "global", externs, graph, index = index)
                    val width = when (v) {
                        is Value.I32 -> 4
                        is Value.I64 -> 8
                        else -> error("a fixed image requires integer globals")
                    }
                    image.globals[index] = absolutePosition() - width
                }
            }
        }
        writer.section(SECTION_VALUE_STACK) {
            values(state.valueStack(), "value stack slot", externs, graph)
        }
        writer.section(SECTION_FRAMES) {
            frames(state.frames, externs, graph, embedded = false)
        }
        writer.section(SECTION_PENDING_IMPORT) {
            val pending = state.pendingImport
            u8(if (pending == null) 0 else 1)
            if (pending != null) {
                u32(pending.functionIndex)
                values(pending.arguments(), "pending import argument", externs, graph)
            }
            state.hostCall?.let { hostSnapshot(it, limits) }
        }
        writer.section(SECTION_SEGMENTS) {
            u32(state.instance.elementSegmentsDropped.size)
            state.instance.elementSegmentsDropped.forEach { dropped ->
                u8(if (dropped) 1 else 0)
            }
            val dataSegments = state.instance.dataPayloads
            u32(dataSegments.size)
            dataSegments.forEach { bytes ->
                bytePayload(bytes.size, bytes::copyInto)
            }
            val elements = state.instance.elementValues
            if (elements.isNotEmpty()) {
                u32(elements.size)
                for (segmentIndex in elements.keys.sorted()) {
                    val segment = elements.getValue(segmentIndex)
                    u32(segmentIndex)
                    values(segment.values(), "element segment $segmentIndex slot", externs, graph)
                }
            }
        }
        if (graph.nodeCount > 0) {
            writer.section(SECTION_HEAP_GRAPH) {
                graph.writeTo(this)
            }
        }
        if (hasCaughtExceptions) {
            writer.section(SECTION_CAUGHT_EXCEPTIONS) {
                u32(state.frames.size)
                state.frames.forEachIndexed { frameIndex, frame ->
                    u32(frame.controls.size)
                    frame.controls.forEachIndexed { controlIndex, control ->
                        value(
                            Value.Ref.Exn(control.caughtException),
                            "frame $frameIndex control $controlIndex caught exception",
                            externs,
                            graph,
                        )
                    }
                }
            }
        }
        // Host state is the last section. Account for all other bytes, including
        // deferred memories, before asking participants for their payloads.
        val hostStates = if (directMemories != null && preCapturedHostStates == null) {
            emptyList()
        } else {
            captureHostStates(
                store, instance, hooks, limits, otherSections, writer.remaining, preCapturedHostStates,
            )
        }
        if (hostStates.isNotEmpty()) {
            writer.patchU64(flagsOffset, flags or FLAG_HOST_STATE)
            writer.patchU16(countOffset, otherSections + 1)
            writer.section(SECTION_HOST_STATE) {
                u32(hostStates.size)
                hostStates.forEach { hostSnapshot(it, limits) }
            }
        }
        return writer.finish(destination)
    }

    fun inspect(bytes: SnapshotSource, limits: SnapshotLimits): SnapshotHeader {
        val parsed = parseHeader(bytes, limits)
        repeat(parsed.header.sectionCount) {
            parsed.reader.u16("section id")
            parsed.reader.u16("section flags")
            val size = parsed.reader.length("section payload", limits.maxSectionBytes)
            parsed.reader.skip(size, "section payload")
        }
        parsed.reader.requireEof("snapshot")
        return parsed.header
    }

    fun decode(
        bytes: SnapshotSource,
        hooks: SnapshotHooks?,
        limits: SnapshotLimits,
        readMemory: ((Int, Int) -> RuntimeMemorySnapshot)? = null,
        module: Module? = null,
        aliases: ImportAliases = ImportAliases.NONE,
        storage: StorageAllowance? = null,
        component: ComponentHeap? = null,
        checkTarget: ((SnapshotHeader, SnapshotConfiguration, Int) -> Unit)? = null,
    ): DecodedSnapshot {
        val parsed = parseHeader(bytes, limits)
        val header = parsed.header
        if (header.featureFlags and KNOWN_FLAGS.inv() != 0uL) {
            throw SnapshotFormatException(
                "unsupported feature flags 0x${(header.featureFlags and KNOWN_FLAGS.inv()).toString(16)}",
            )
        }
        if (header.featureFlags and FLAG_CANONICAL_NANS == 0uL) {
            throw SnapshotFormatException("snapshot does not declare canonical NaN mode")
        }

        var configurationPayload: SnapshotReader? = null
        var memoriesPayload: SnapshotReader? = null
        var tablesPayload: SnapshotReader? = null
        var globalsPayload: SnapshotReader? = null
        var stackPayload: SnapshotReader? = null
        var framesPayload: SnapshotReader? = null
        var pendingPayload: SnapshotReader? = null
        var segmentsPayload: SnapshotReader? = null
        var graphPayload: SnapshotReader? = null
        var caughtPayload: SnapshotReader? = null
        var hostStatePayload: SnapshotReader? = null
        val seen = mutableSetOf<Int>()

        repeat(header.sectionCount) {
            val id = parsed.reader.u16("section id")
            val sectionFlags = parsed.reader.u16("section flags")
            val size = parsed.reader.length("section $id payload", limits.maxSectionBytes)
            val payload = parsed.reader.slice(size, "section $id payload")
            if (id in SECTION_CONFIGURATION..SECTION_HOST_STATE) {
                if (!seen.add(id)) {
                    throw SnapshotFormatException("duplicate section $id")
                }
                if (sectionFlags != 0) {
                    throw SnapshotFormatException("section $id has unsupported flags $sectionFlags")
                }
            }
            when (id) {
                SECTION_CONFIGURATION -> configurationPayload = payload
                SECTION_MEMORIES -> memoriesPayload = payload
                SECTION_TABLES -> tablesPayload = payload
                SECTION_GLOBALS -> globalsPayload = payload
                SECTION_VALUE_STACK -> stackPayload = payload
                SECTION_FRAMES -> framesPayload = payload
                SECTION_PENDING_IMPORT -> pendingPayload = payload
                SECTION_SEGMENTS -> segmentsPayload = payload
                SECTION_HEAP_GRAPH -> graphPayload = payload
                SECTION_CAUGHT_EXCEPTIONS -> caughtPayload = payload
                SECTION_HOST_STATE -> hostStatePayload = payload
                else -> Unit // Unknown self-describing sections are safely skipped.
            }
        }
        parsed.reader.requireEof("snapshot")
        val seenRequired = seen.count { it in SECTION_CONFIGURATION..SECTION_SEGMENTS }
        if (seenRequired != REQUIRED_SECTION_COUNT) {
            val missing = (SECTION_CONFIGURATION..SECTION_SEGMENTS).filterNot(seen::contains)
            throw SnapshotFormatException("missing required sections ${missing.joinToString()}")
        }
        val declaresGraph = header.featureFlags and FLAG_HEAP_GRAPH != 0uL
        if (declaresGraph != (graphPayload != null)) {
            throw SnapshotFormatException(
                if (declaresGraph) {
                    "snapshot declares a heap graph but has no heap graph section"
                } else {
                    "snapshot has a heap graph section without the heap graph feature flag"
                },
            )
        }
        val declaresCaughtExceptions =
            header.featureFlags and FLAG_CAUGHT_EXCEPTIONS != 0uL
        if (declaresCaughtExceptions != (caughtPayload != null)) {
            throw SnapshotFormatException(
                if (declaresCaughtExceptions) {
                    "snapshot declares caught exceptions but has no caught-exceptions section"
                } else {
                    "snapshot has a caught-exceptions section without its feature flag"
                },
            )
        }
        val declaresHostState = header.featureFlags and FLAG_HOST_STATE != 0uL
        if (declaresHostState != (hostStatePayload != null)) {
            throw SnapshotFormatException(
                if (declaresHostState) {
                    "snapshot declares host state but has no host-state section"
                } else {
                    "snapshot has a host-state section without its feature flag"
                },
            )
        }

        val configReader = configurationPayload!!
        val maxFrames = configReader.int("maximum frames")
        val maxValues = configReader.int("maximum value stack slots")
        if (maxFrames == 0 || maxValues == 0) {
            throw SnapshotFormatException("frame and value stack limits must be positive")
        }
        val policy = ExecutionLimits(
            maxFrames = maxFrames,
            maxValueStackSlots = maxValues,
            maxGcArrayElements = configReader.int("maximum GC array elements"),
            maxLocalStackSlots = configReader.int("maximum local stack slots"),
            maxGcHeapBytes = configReader.limit("GC heap"),
            maxMemoryBytes = configReader.limit("memory bytes"),
            maxTableElements = configReader.limit("table elements"),
        )
        val configuration = SnapshotConfiguration(
            limits = policy,
            checkpointInterval = configReader.int("checkpoint interval"),
            fuelEnabled = configReader.boolean("fuel enabled"),
            fuelExhaustionPolicy = when (configReader.u8("fuel policy")) {
                0 -> FuelExhaustionPolicy.Trap
                1 -> FuelExhaustionPolicy.Suspend
                else -> throw SnapshotFormatException("unknown fuel exhaustion policy")
            },
        )
        val reserved = configReader.u16("configuration reserved field")
        if (reserved != 0) throw SnapshotFormatException("configuration reserved field is non-zero")
        val fuel = configReader.i64("fuel")
        if (fuel < 0) throw SnapshotFormatException("fuel is negative")
        val checkpointCountdown = configReader.int("checkpoint countdown")

        // Reject incompatible bindings before copying memory or calling host hooks.
        val hostCount = hostStatePayload?.count("host participant", limits.maxHostParticipants, 10) ?: 0
        checkTarget?.invoke(header, configuration, hostCount)
        configReader.requireAliases("memory", aliases.memories)
        configReader.requireAliases("table", aliases.tables)
        configReader.requireAliases("global", aliases.globals)
        configReader.requireAliases("tag", aliases.tags)
        configReader.requireEof("configuration section")

        val storageLimits = limits.boundStorage(policy)
        val memories = decodeMemories(
            memoriesPayload!!, storageLimits, readMemory, storage, header.featureFlags and FLAG_SPARSE_MEMORY != 0uL,
        )
        val externs = ExternDecoder(hooks)
        val graph = graphPayload?.let { decodeHeapGraph(it, externs, limits, policy, module, component) }
            ?: DecodedGraph(component?.nodes.orEmpty(), component)
        val tables = decodeTables(tablesPayload!!, externs, graph, storageLimits, storage)
        val globals = decodeValues(
            globalsPayload!!,
            "global",
            limits.maxGlobals,
            externs,
            graph,
            limits,
        )
        val valueStack = decodeValues(
            stackPayload!!,
            "value stack slot",
            minOf(limits.maxValues, policy.maxValueStackSlots),
            externs,
            graph,
            limits,
        )
        val baseFrames = decodeFrames(framesPayload!!, externs, graph, limits, policy)
        val frames = caughtPayload?.let {
            decodeCaughtExceptions(it, baseFrames, externs, graph, limits)
        } ?: baseFrames
        val pending = decodePendingImport(pendingPayload!!, externs, graph, limits)
        val hostCall = if (header.featureFlags and FLAG_HOST_RETURN != 0uL) {
            pendingPayload.hostSnapshot(limits, "host return")
        } else null
        pendingPayload.requireEof("pending import section")
        val segments = decodeSegments(
            segmentsPayload!!, externs, graph, limits,
            hasValues = header.featureFlags and FLAG_ELEMENT_VALUES != 0uL,
            readMemory = readMemory,
        )
        val hostStates = hostStatePayload?.let { decodeHostStates(it, limits, hostCount) }
            ?: emptyList()
        fun checkFlag(flag: ULong, actual: Boolean, label: String) {
            if (actual != (header.featureFlags and flag != 0uL)) {
                throw SnapshotFormatException("$label disagree with the feature flags")
            }
        }
        checkFlag(FLAG_PENDING_IMPORT, pending != null, "pending imports")
        checkFlag(FLAG_EXECUTION_STACKS, frames.isNotEmpty() || valueStack.isNotEmpty(), "execution stacks")
        checkFlag(FLAG_EXTERN_REFS, externs.hasExternRefs, "external references")
        checkFlag(FLAG_HOST_EXTERN_REFS, externs.hasHostExternRefs, "host references")
        checkFlag(FLAG_CONVERTED_REFS, graph.hasConvertedRefs, "converted references")
        checkFlag(FLAG_EXTERNALIZED_GUEST_REFS, graph.hasExternalizedGuestRefs, "externalized guest references")
        externs.throwIfMissing()

        val instance = RuntimeInstanceSnapshot(
            aliases = aliases,
            memories = memories,
            tables = tables,
            globals = globals,
            elementSegmentsDropped = segments.dropped,
            dataPayloads = segments.data,
            elementValues = segments.values,
        )
        val state = RuntimeStoreSnapshot(
            instance = instance,
            valueStack = valueStack,
            frames = frames,
            pendingImport = pending,
            hostCall = hostCall,
            fuel = fuel,
            instructionsUntilCheckpoint = checkpointCountdown,
        )
        return DecodedSnapshot(header, configuration, state, hostStates)
    }

    private fun parseHeader(bytes: SnapshotSource, limits: SnapshotLimits): ParsedHeader {
        if (bytes.size > limits.maxSnapshotBytes) {
            throw SnapshotFormatException(
                "snapshot has ${bytes.size} bytes; limit is ${limits.maxSnapshotBytes}",
            )
        }
        val reader = SnapshotReader(SnapshotInput(bytes))
        val actualMagic = reader.bytes(magic.size, "magic")
        if (!actualMagic.contentEquals(magic)) {
            throw SnapshotFormatException("bad snapshot magic")
        }
        val formatVersion = reader.u16("format version")
        if (formatVersion != KwasmSnapshot.FORMAT_VERSION) {
            throw SnapshotFormatException(
                "unsupported snapshot format version $formatVersion",
            )
        }
        val flags = reader.u64("feature flags")
        val runtimeVersion = reader.utf8U16(
            limits.maxRuntimeVersionBytes,
            "runtime version",
        )
        val moduleHash = reader.bytes(32, "module SHA-256")
        val sectionCount = reader.u16("section count")
        if (sectionCount > limits.maxSections) {
            throw SnapshotFormatException(
                "section count $sectionCount exceeds limit ${limits.maxSections}",
            )
        }
        return ParsedHeader(
            SnapshotHeader(formatVersion, runtimeVersion, flags, moduleHash, sectionCount),
            reader,
        )
    }

    private fun SnapshotLimits.boundStorage(policy: ExecutionLimits): SnapshotLimits {
        val bytes = policy.maxMemoryBytes
        val elements = policy.maxTableElements
        if (bytes >= maxTotalMemoryBytes && elements >= maxTableElements) return this
        return copy(
            maxTotalMemoryBytes = minOf(maxTotalMemoryBytes, bytes),
            maxTableElements = minOf(maxTableElements.toLong(), elements).toInt(),
        )
    }

    private fun decodeMemories(
        reader: SnapshotReader,
        limits: SnapshotLimits,
        readMemory: ((Int, Int) -> RuntimeMemorySnapshot)?,
        available: StorageAllowance?,
        sparse: Boolean,
    ): List<RuntimeMemorySnapshot> {
        var remainingRuns = limits.maxMemoryRuns
        var sawSparse = false
        val count = reader.count("memory", limits.maxMemories, 8)
        var total = 0L
        val memories = ArrayList<RuntimeMemorySnapshot>(count)
        repeat(count) { index ->
            val size = reader.i64("memory $index bytes")
            total = checkedAdd(total, size, "total memory byte count")
            if (total > limits.maxTotalMemoryBytes) {
                throw SnapshotFormatException(
                    "total memory bytes $total exceed limit ${limits.maxTotalMemoryBytes}",
                )
            }
            if (available != null && total > available.memoryBytes) {
                throw SnapshotStateException("the target store has only ${available.memoryBytes} memory bytes available")
            }
            if (size <= MemoryInstance.MAX_CONTIGUOUS_BYTES) {
                memories += reader.memory(size.toInt(), "memory $index bytes", readMemory)
                return@repeat
            }
            if (!sparse) {
                throw SnapshotFormatException("invalid sparse memory $index size or missing feature flag")
            }
            sawSparse = true
            val full = size / MemoryInstance.STORAGE_BLOCK_BYTES
            val tail = (size % MemoryInstance.STORAGE_BLOCK_BYTES).toInt()
            val runCount = reader.count("memory $index run", remainingRuns, 17)
            remainingRuns -= runCount
            val runs = ArrayList<RuntimeMemoryRun>(runCount)
            var end = 0L
            repeat(runCount) {
                val first = reader.i64("first page")
                val length = reader.i64("page count")
                val fill = reader.u8("page fill").toByte()
                val raw = fill == 0.toByte()
                val partial = first == full && tail > 0
                if (first < end || length <= 0 || (raw && length != 1L) ||
                    (if (partial) !raw else length > full - first)
                ) throw SnapshotFormatException("invalid block range in memory $index")
                val data = if (raw) {
                    reader.memory(if (partial) tail else MemoryInstance.STORAGE_BLOCK_BYTES, "block data", readMemory)
                } else null
                runs += RuntimeMemoryRun(first, length, fill, data)
                end = first + length
            }
            memories += RuntimeMemorySnapshot.segmented(size, runs)
        }
        if (sawSparse != sparse) throw SnapshotFormatException("inconsistent sparse memory flag")
        reader.requireEof("memories section")
        return memories
    }

    private fun decodeTables(
        reader: SnapshotReader,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
        available: StorageAllowance?,
    ): List<RuntimeTableSnapshot> {
        val count = reader.count("table", limits.maxTables, 4)
        var totalElements = 0L
        val tables = ArrayList<RuntimeTableSnapshot>(count)
        repeat(count) { tableIndex ->
            val elementCount = reader.count(
                "table $tableIndex element",
                limits.maxTableElements,
                1,
            )
            totalElements = checkedAdd(totalElements, elementCount.toLong(), "table element count")
            if (totalElements > limits.maxTableElements) {
                throw SnapshotFormatException(
                    "total table elements $totalElements exceed limit ${limits.maxTableElements}",
                )
            }
            if (available != null && totalElements > available.tableElements) {
                throw SnapshotStateException("the target store has only ${available.tableElements} table slots available")
            }
            val prefix = "table $tableIndex element"
            val values = ArrayList<Value.Ref>(elementCount)
            repeat(elementCount) { elementIndex ->
                val value = reader.value(prefix, externs, graph, limits, index = elementIndex)
                values += value as? Value.Ref
                    ?: throw SnapshotFormatException(
                        "table $tableIndex element $elementIndex is not a reference",
                    )
            }
            tables += RuntimeTableSnapshot(values)
        }
        reader.requireEof("tables section")
        return tables
    }

    private fun decodeValues(
        reader: SnapshotReader,
        label: String,
        maximum: Int,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits = SnapshotLimits(),
        embedded: Boolean = false,
    ): List<Value> {
        val count = reader.count(label, maximum, 1)
        val values = ArrayList<Value>(count)
        repeat(count) { index ->
            values += reader.value(label, externs, graph, limits, index = index)
        }
        if (!embedded) reader.requireEof("$label section")
        return values
    }

    private fun decodeFrames(
        reader: SnapshotReader,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
        policy: ExecutionLimits,
        embedded: Boolean = false,
        localBudget: Int = policy.maxLocalStackSlots,
    ): List<RuntimeFrameSnapshot> {
        val count = reader.count("frame", minOf(limits.maxFrames - graph.parkedFrames, policy.maxFrames), 16)
        if (embedded) graph.parkedFrames += count
        var remainingLocals = minOf(policy.maxLocalStackSlots, localBudget)
        val frames = ArrayList<RuntimeFrameSnapshot>(count)
        repeat(count) { frameIndex ->
            val functionIndex = reader.int("frame $frameIndex function index")
            val stackBase = reader.int("frame $frameIndex stack base")
            val localCount = reader.count(
                "frame $frameIndex local",
                minOf(limits.maxLocalsPerFrame, remainingLocals),
                1,
            )
            remainingLocals -= localCount
            val prefix = "frame $frameIndex local"
            val locals = ArrayList<Value>(localCount)
            repeat(localCount) { localIndex ->
                locals += reader.value(prefix, externs, graph, limits, index = localIndex)
            }
            val controlCount = reader.count(
                "frame $frameIndex control",
                limits.maxControlsPerFrame,
                28,
            )
            val controls = ArrayList<RuntimeControlSnapshot>(controlCount)
            val route = RuntimeBodyPathBuilder()
            var path = emptyList<RuntimeBodyStep>()
            repeat(controlCount) { controlIndex ->
                val kindCode = reader.u8("frame $frameIndex control $controlIndex kind")
                val kind = ControlKind.entries.getOrNull(kindCode)
                    ?: throw SnapshotFormatException(
                        "frame $frameIndex control $controlIndex has unknown kind $kindCode",
                    )
                if (reader.u8("control reserved byte") != 0 ||
                    reader.u16("control reserved field") != 0
                ) {
                    throw SnapshotFormatException(
                        "frame $frameIndex control $controlIndex has non-zero reserved fields",
                    )
                }
                val pc = reader.int("frame $frameIndex control $controlIndex pc")
                val controlStackBase = reader.int(
                    "frame $frameIndex control $controlIndex stack base",
                )
                val parameterCount = reader.int(
                    "frame $frameIndex control $controlIndex parameter count",
                )
                val resultCount = reader.int(
                    "frame $frameIndex control $controlIndex result count",
                )
                val labelArity = reader.int(
                    "frame $frameIndex control $controlIndex label arity",
                )
                val pathCount = reader.count(
                    "frame $frameIndex control $controlIndex body path",
                    limits.maxBodyPathDepth,
                    12,
                )
                if (pathCount != controlIndex) {
                    throw SnapshotFormatException(
                        "frame $frameIndex control $controlIndex has unexpected path depth $pathCount",
                    )
                }
                repeat(pathCount) { pathIndex ->
                    val instructionIndex = reader.int("body path instruction")
                    val branchCode = reader.u8("control body branch")
                    val branch = RuntimeBodyBranch.entries.getOrNull(branchCode)
                        ?: throw SnapshotFormatException(
                            "frame $frameIndex control $controlIndex body path $pathIndex " +
                                "has unknown branch $branchCode",
                        )
                    if (reader.u8("body path reserved byte") != 0 ||
                        reader.u16("body path reserved field") != 0
                    ) {
                        throw SnapshotFormatException("control body path has non-zero reserved fields")
                    }
                    val branchIndex = reader.i32("control body branch index")
                    if (
                        branch == RuntimeBodyBranch.Catch && branchIndex < 0 ||
                        branch != RuntimeBodyBranch.Catch && branchIndex != -1
                    ) {
                        throw SnapshotFormatException(
                            "control body path has invalid branch index $branchIndex for $branch",
                        )
                    }
                    if (pathIndex == path.size) {
                        path = route.append(RuntimeBodyStep(instructionIndex, branch, branchIndex))
                    } else {
                        val previous = path[pathIndex]
                        if (previous.instructionIndex != instructionIndex ||
                            previous.branch != branch || previous.branchIndex != branchIndex
                        ) {
                            throw SnapshotFormatException(
                                "frame $frameIndex control $controlIndex path disagrees with parent at $pathIndex",
                            )
                        }
                    }
                }
                controls += RuntimeControlSnapshot(
                    kind,
                    path,
                    pc,
                    controlStackBase,
                    parameterCount,
                    resultCount,
                    labelArity,
                    caughtException = if (embedded) {
                        (reader.value("suspended exception", externs, graph, limits) as? Value.Ref.Exn
                            ?: throw SnapshotFormatException("invalid suspended exception")).value
                    } else null,
                )
            }
            frames += RuntimeFrameSnapshot(functionIndex, locals, stackBase, controls)
        }
        if (!embedded) reader.requireEof("frames section")
        return frames
    }

    private fun decodePendingImport(
        reader: SnapshotReader,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
    ): RuntimePendingImportSnapshot? {
        val present = reader.boolean("pending import presence")
        val result = if (present) {
            val functionIndex = reader.int("pending import function index")
            val count = reader.count("pending import argument", limits.maxValues, 1)
            val arguments = ArrayList<Value>(count)
            repeat(count) { index ->
                arguments += reader.value("pending import argument", externs, graph, limits, index = index)
            }
            RuntimePendingImportSnapshot(functionIndex, arguments)
        } else {
            null
        }
        return result
    }

    private fun decodeCaughtExceptions(
        reader: SnapshotReader,
        frames: List<RuntimeFrameSnapshot>,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
    ): List<RuntimeFrameSnapshot> {
        val frameCount = reader.count("caught-exception frame", limits.maxFrames, 4)
        if (frameCount != frames.size) {
            throw SnapshotFormatException(
                "caught-exception frame count $frameCount does not match frame count ${frames.size}",
            )
        }
        val result = ArrayList<RuntimeFrameSnapshot>(frameCount)
        frames.forEachIndexed { frameIndex, frame ->
            val controlCount = reader.count(
                "frame $frameIndex caught-exception control",
                limits.maxControlsPerFrame,
                2,
            )
            if (controlCount != frame.controls.size) {
                throw SnapshotFormatException(
                    "frame $frameIndex caught-exception control count $controlCount " +
                        "does not match control count ${frame.controls.size}",
                )
            }
            val controls = ArrayList<RuntimeControlSnapshot>(controlCount)
            frame.controls.forEachIndexed { controlIndex, control ->
                val reference = reader.value(
                    "frame $frameIndex control $controlIndex caught exception",
                    externs,
                    graph,
                    limits,
                ) as? Value.Ref.Exn ?: throw SnapshotFormatException(
                    "frame $frameIndex control $controlIndex caught exception " +
                        "is not an exception reference",
                )
                controls += RuntimeControlSnapshot(
                    kind = control.kind,
                    bodyPath = control.bodyPath,
                    pc = control.pc,
                    stackBase = control.stackBase,
                    parameterCount = control.parameterCount,
                    resultCount = control.resultCount,
                    labelArity = control.labelArity,
                    caughtException = reference.value,
                )
            }
            result += RuntimeFrameSnapshot(
                functionIndex = frame.functionIndex,
                locals = frame.locals(),
                stackBase = frame.stackBase,
                controls = controls,
            )
        }
        reader.requireEof("caught-exceptions section")
        return result
    }

    private fun decodeHeapGraph(
        reader: SnapshotReader,
        externs: ExternDecoder,
        limits: SnapshotLimits,
        policy: ExecutionLimits,
        module: Module?,
        component: ComponentHeap?,
    ): DecodedGraph {
        val count = reader.count("heap node", limits.maxHeapObjects, 12)
        val descriptors = ArrayList<GuestHeapNode>(count)
        val continuationSizes = mutableMapOf<GuestContinuation, Int>()
        var totalValues = 0L
        var heapBytes = 0L
        var minimumBytes = count * 12L
        val available = reader.remaining
        // Every node must exist before we resolve forward and cyclic references. Reserve
        // room for the rest of the directory and all known payloads before allocating.
        repeat(count) { index ->
            val kind = reader.u8("heap node $index kind")
            val member = reader.u8("heap node $index member") or (reader.u16("heap node $index member") shl 8)
            if (component == null && member != 0) {
                throw SnapshotFormatException("heap node $index has non-zero reserved fields")
            }
            val typeIndex = reader.int("heap node $index type/tag index")
            val size = reader.int("heap node $index value count")
            totalValues += size
            if (totalValues > limits.maxHeapValues) {
                throw SnapshotFormatException("heap graph value count $totalValues exceeds limit ${limits.maxHeapValues}")
            }
            val owner = component?.let { graph ->
                graph.instances.getOrNull(member)
                    ?: throw SnapshotFormatException("heap node $index has unknown member $member")
            }
            val type = (owner?.module ?: module)?.types?.getOrNull(typeIndex)
            val width = when (kind) {
                0 -> {
                    if (type !is StructType || type.fields.size != size) {
                        throw SnapshotFormatException("heap node $index has an invalid struct type or field count")
                    }
                    if (type.descriptor != null) {
                        if (++totalValues > limits.maxHeapValues) {
                            throw SnapshotFormatException("descriptor exceeds the heap value budget")
                        }
                        minimumBytes += 6 // node id plus reference tag and presence
                    }
                    heapBytes += GcHeapCost.struct(type)
                    1
                }
                1 -> {
                    if (type !is ArrayType) throw SnapshotFormatException("heap node $index has an invalid array type")
                    if (size > policy.maxGcArrayElements) {
                        throw SnapshotFormatException("heap node $index exceeds the per-array limit ${policy.maxGcArrayElements}")
                    }
                    heapBytes += GcHeapCost.array(type.field.storage, size)
                    type.field.storage.numericWidth.coerceAtLeast(1)
                }
                2 -> {
                    heapBytes += GcHeapCost.exception(size)
                    1
                }
                3 -> {
                    if (type !is ContType) throw SnapshotFormatException("heap node $index has an invalid continuation type")
                    heapBytes += GcHeapCost.continuation(0, 0, 0)
                    1
                }
                else -> throw SnapshotFormatException("heap node $index has unknown kind $kind")
            }
            if (heapBytes > policy.maxGcHeapBytes) {
                throw SnapshotFormatException("heap node $index exceeds the guest heap limit")
            }
            if (size.toLong() * width > Int.MAX_VALUE && width > 1) {
                throw SnapshotFormatException("heap node $index exceeds the numeric payload limit")
            }
            minimumBytes += size.toLong() * width
            if (minimumBytes > available) {
                throw SnapshotFormatException("heap node $index does not fit in the heap section")
            }
            val node = when (kind) {
                0 -> StructObject(null, typeIndex, type as StructType)
                1 -> ArrayObject(null, typeIndex, (type as ArrayType).field.storage, size)
                2 -> GuestException(typeIndex, size)
                else -> GuestContinuation(typeIndex).also { continuationSizes[it] = size }
            }
            if (owner != null) checkNotNull(component).owners.record(node, owner)
            descriptors += node
        }
        val graph = DecodedGraph(component?.nodes?.apply { addAll(descriptors) } ?: descriptors, component)
        descriptors.forEachIndexed { index, node ->
            val prefix = "heap node $index value"
            when {
                node is ArrayObject && node.isNumeric -> reader.numericArray(node, prefix)
                node is GcObject -> {
                    for (i in node.indices) {
                        node.restoreSlot(i, reader.value(prefix, externs, graph, limits, index = i))
                    }
                    if (node is StructObject && node.hasDescriptor) {
                        val descriptor = reader.value("heap node $index descriptor", externs, graph, limits) as? Value.Ref.Gc
                        if (descriptor?.value !is StructObject) throw SnapshotFormatException("invalid struct descriptor")
                        node.initializeDescriptor(descriptor)
                    }
                }
                node is GuestContinuation -> {
                    val size = continuationSizes.getValue(node)
                    val state = decodeContinuation(reader, externs, graph, limits, policy, size)
                    heapBytes += state.heapBytes - GcHeapCost.continuation(0, 0, 0)
                    if (heapBytes > policy.maxGcHeapBytes) throw SnapshotFormatException("continuation exceeds guest heap limit")
                    node.restore(state)
                }
                node is GuestException -> node.restoreArguments { i ->
                    reader.value(prefix, externs, graph, limits, index = i)
                }
            }
        }
        reader.requireEof("heap graph section")
        return graph
    }

    private fun decodeContinuation(
        reader: SnapshotReader,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
        policy: ExecutionLimits,
        size: Int,
    ): RuntimeContinuationSnapshot {
        val kind = reader.u8("continuation state")
        val bound = if (kind == 0) emptyList() else {
            decodeValues(reader, "bound argument", minOf(size, limits.maxValues), externs, graph, limits, embedded = true)
        }
        val state = when (kind) {
            0 -> RuntimeContinuationSnapshot(null, bound, emptyList(), emptyList())
            1 -> {
                val entry = reader.value("continuation entry", externs, graph, limits) as? Value.Ref.Func
                    ?: throw SnapshotFormatException("invalid continuation function")
                if (entry.index < 0) throw SnapshotFormatException("null continuation function")
                RuntimeContinuationSnapshot(entry, bound, emptyList(), emptyList())
            }
            2, 3 -> {
                val maximum = minOf(size - bound.size, limits.maxValues, policy.maxValueStackSlots)
                val values = decodeValues(reader, "suspended operand", maximum, externs, graph, limits, embedded = true)
                val frames = decodeFrames(
                    reader, externs, graph, limits, policy,
                    embedded = true, localBudget = size - bound.size - values.size,
                )
                if (frames.isEmpty()) throw SnapshotFormatException("empty suspended stack")
                val members = if (kind == 2) null else {
                    val group = graph.component ?: throw SnapshotFormatException("frame members outside a snapshot graph")
                    IntArray(frames.size) {
                        val index = reader.int("continuation frame $it member")
                        if (index !in group.instances.indices) throw SnapshotFormatException("unknown frame member $index")
                        index
                    }
                }
                RuntimeContinuationSnapshot(null, bound, values, frames, members)
            }
            else -> throw SnapshotFormatException("unknown continuation state $kind")
        }
        if (state.size != size) throw SnapshotFormatException("continuation slot count mismatch")
        return state
    }

    private data class Segments(
        val dropped: List<Boolean>,
        val data: List<RuntimeMemorySnapshot>,
        val values: Map<Int, RuntimeTableSnapshot>,
    )

    private fun decodeSegments(
        reader: SnapshotReader,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
        hasValues: Boolean,
        readMemory: ((Int, Int) -> RuntimeMemorySnapshot)?,
    ): Segments {
        val elementCount = reader.count("element segment", limits.maxSegments, 1)
        val dropped = ArrayList<Boolean>(elementCount)
        repeat(elementCount) { index ->
            dropped += reader.boolean("element segment $index dropped")
        }
        val dataCount = reader.count("data segment", limits.maxSegments, 8)
        val data = ArrayList<RuntimeMemorySnapshot>(dataCount)
        repeat(dataCount) { index ->
            val size = reader.length("data segment $index bytes", limits.maxBlobBytes)
            data += reader.memory(size, "data segment $index bytes", readMemory)
        }
        val values = mutableMapOf<Int, RuntimeTableSnapshot>()
        if (hasValues) {
            val count = reader.count("live element segment", elementCount, 9)
            if (count == 0) throw SnapshotFormatException("empty live element segment list")
            var previous = -1
            var remaining = limits.maxValues
            repeat(count) {
                val index = reader.int("live element segment index")
                if (index <= previous || index >= elementCount || dropped[index]) {
                    throw SnapshotFormatException("invalid live element segment index $index")
                }
                previous = index
                val size = reader.count("element segment $index value", remaining, 1)
                if (size == 0) throw SnapshotFormatException("empty live element segment $index")
                remaining -= size
                val prefix = "element segment $index slot"
                val refs = List(size) { slot ->
                    reader.value(prefix, externs, graph, limits, index = slot) as? Value.Ref
                        ?: throw SnapshotFormatException("$prefix $slot is not a reference")
                }
                values[index] = RuntimeTableSnapshot(refs)
            }
        }
        reader.requireEof("segments section")
        return Segments(dropped, data, values)
    }

    private fun SnapshotWriter.hostSnapshot(snapshot: RuntimeHostSnapshot, limits: SnapshotLimits) {
        if (snapshot.size > limits.maxHostParticipantStateBytes) {
            throw SnapshotStateException("host payload exceeds limit ${limits.maxHostParticipantStateBytes}")
        }
        utf8U16(snapshot.participantId, limits.maxHostParticipantIdBytes, "host participant id")
        bytePayload(snapshot.size, snapshot::copyInto)
    }

    private fun SnapshotReader.hostSnapshot(limits: SnapshotLimits, label: String): RuntimeHostSnapshot {
        val id = utf8U16(limits.maxHostParticipantIdBytes, "$label id")
        if (id.isBlank() || '\u0000' in id) {
            throw SnapshotFormatException("$label id must be non-blank and contain no NUL")
        }
        val description = "$label '$id' state"
        val size = length(description, limits.maxHostParticipantStateBytes)
        return RuntimeHostSnapshot(id, memory(size, description))
    }

    private fun decodeHostStates(
        reader: SnapshotReader,
        limits: SnapshotLimits,
        count: Int,
    ): List<RuntimeHostSnapshot> {
        val seen = mutableSetOf<String>()
        val snapshots = ArrayList<RuntimeHostSnapshot>(count)
        repeat(count) { index ->
            val snapshot = reader.hostSnapshot(limits, "host participant $index")
            if (!seen.add(snapshot.participantId)) {
                throw SnapshotFormatException("duplicate host participant '${snapshot.participantId}'")
            }
            snapshots += snapshot
        }
        reader.requireEof("host-state section")
        return snapshots
    }

    private fun checkedAdd(a: Long, b: Long, label: String): Long {
        if (b < 0 || Long.MAX_VALUE - a < b) {
            throw SnapshotFormatException("$label overflows")
        }
        return a + b
    }

    fun checkInstanceLimits(
        instance: Instance, limits: SnapshotLimits, local: Boolean = false, storage: GraphStorage? = null,
    ) {
        checkSectionCount(REQUIRED_SECTION_COUNT, limits)
        if (instance.module.elementSegments.size > limits.maxSegments ||
            instance.module.dataSegments.size > limits.maxSegments
        ) {
            throw SnapshotStateException("segment count exceeds limit ${limits.maxSegments}")
        }
        val memories = storage?.memories ?: if (local) instance.memories.drop(instance.imports.memories.size) else instance.snapshotMemories
        val tables = storage?.tables ?: if (local) instance.tables.drop(instance.imports.tables.size) else instance.snapshotTables
        checkStorageLimits(
            memories.size, { memories[it].byteSize },
            tables.size, tables.sumOf { it.size.toLong() },
            limits,
        )
    }

    private fun checkSectionCount(count: Int, limits: SnapshotLimits) {
        if (count > limits.maxSections) {
            throw SnapshotStateException("section count $count exceeds limit ${limits.maxSections}")
        }
    }

    private fun checkStorageLimits(
        memoryCount: Int,
        memorySize: (Int) -> Long,
        tableCount: Int,
        tableElements: Long,
        limits: SnapshotLimits,
    ) {
        if (memoryCount > limits.maxMemories) {
            throw SnapshotStateException("memory count $memoryCount exceeds limit ${limits.maxMemories}")
        }
        var memoryBytes = 0L
        var sectionBytes = 4L + memoryCount * 8L
        repeat(memoryCount) {
            val size = memorySize(it)
            if (size > limits.maxTotalMemoryBytes - memoryBytes) {
                throw SnapshotStateException("total memory bytes exceed limit ${limits.maxTotalMemoryBytes}")
            }
            memoryBytes += size
            // Sparse runs are counted exactly by the writer after freezing the pages.
            sectionBytes += if (size > MemoryInstance.MAX_CONTIGUOUS_BYTES) 4L else size
        }
        if (sectionBytes > limits.maxSectionBytes) {
            throw SnapshotStateException(
                "memory section has $sectionBytes bytes; limit is ${limits.maxSectionBytes}",
            )
        }
        // Even before adding the other sections, this one needs its 12-byte header.
        if (sectionBytes + 12 > limits.maxSnapshotBytes) {
            throw SnapshotStateException("encoded snapshot exceeds maximum size ${limits.maxSnapshotBytes}")
        }
        if (tableCount > limits.maxTables) {
            throw SnapshotStateException("table count $tableCount exceeds limit ${limits.maxTables}")
        }
        if (tableElements > limits.maxTableElements) {
            throw SnapshotStateException(
                "table element count $tableElements exceeds limit ${limits.maxTableElements}",
            )
        }
    }

    fun checkFrameLimits(frames: List<RuntimeFrameSnapshot>, limits: SnapshotLimits, policy: ExecutionLimits) {
        val maxFrames = minOf(limits.maxFrames, policy.maxFrames)
        if (frames.size > maxFrames) {
            throw SnapshotStateException("frame count exceeds limit $maxFrames")
        }
        var remainingLocals = policy.maxLocalStackSlots
        frames.forEachIndexed { index, frame ->
            if (frame.localCount > remainingLocals) {
                throw SnapshotStateException("local stack exceeds limit ${policy.maxLocalStackSlots}")
            }
            remainingLocals -= frame.localCount
            if (frame.localCount > limits.maxLocalsPerFrame) {
                throw SnapshotStateException(
                    "frame $index local count exceeds limit ${limits.maxLocalsPerFrame}",
                )
            }
            if (frame.controls.size > limits.maxControlsPerFrame) {
                throw SnapshotStateException(
                    "frame $index control count exceeds limit ${limits.maxControlsPerFrame}",
                )
            }
            frame.controls.forEachIndexed { controlIndex, control ->
                if (control.bodyPath.size > limits.maxBodyPathDepth) {
                    throw SnapshotStateException(
                        "frame $index control $controlIndex body path exceeds limit " +
                            limits.maxBodyPathDepth,
                    )
                }
            }
        }
    }

    private fun validateEncodeLimits(
        state: RuntimeStoreSnapshot,
        directMemories: List<MemoryInstance>?,
        limits: SnapshotLimits,
        policy: ExecutionLimits,
    ) {
        checkStorageLimits(
            directMemories?.size ?: state.instance.memories.size,
            { directMemories?.get(it)?.byteSize ?: state.instance.memories[it].byteSize },
            state.instance.tables.size, state.instance.tables.sumOf { it.size.toLong() },
            limits.boundStorage(policy),
        )
        if (state.instance.globals().size > limits.maxGlobals) {
            throw SnapshotStateException(
                "global count exceeds limit ${limits.maxGlobals}",
            )
        }
        val maxValues = minOf(limits.maxValues, policy.maxValueStackSlots)
        if (state.valueStack().size > maxValues) {
            throw SnapshotStateException("value stack size exceeds limit $maxValues")
        }
        checkFrameLimits(state.frames, limits, policy)
        state.pendingImport?.let {
            if (it.arguments().size > limits.maxValues) {
                throw SnapshotStateException(
                    "pending import argument count exceeds limit ${limits.maxValues}",
                )
            }
        }
        if (
            state.instance.elementSegmentsDropped.size > limits.maxSegments ||
            state.instance.dataPayloads.size > limits.maxSegments
        ) {
            throw SnapshotStateException("segment count exceeds limit ${limits.maxSegments}")
        }
        var remaining = limits.maxValues
        for ((index, segment) in state.instance.elementValues) {
            if (state.instance.elementSegmentsDropped.getOrNull(index) != false || segment.size == 0) {
                throw SnapshotStateException("invalid live element segment $index")
            }
            if (segment.size > remaining) {
                throw SnapshotStateException("live element value count exceeds limit ${limits.maxValues}")
            }
            remaining -= segment.size
        }
        state.instance.dataPayloads.forEachIndexed { index, bytes ->
            if (bytes.size > limits.maxBlobBytes) {
                throw SnapshotStateException(
                    "data segment $index has ${bytes.size} bytes; limit is ${limits.maxBlobBytes}",
                )
            }
        }
    }

    /** Enforce host-section limits before retaining the next participant's bytes. */
    private fun captureHostStates(
        store: Store,
        instance: Instance,
        hooks: SnapshotHooks?,
        limits: SnapshotLimits,
        otherSections: Int,
        remaining: Long,
        supplied: List<RuntimeHostSnapshot>?,
    ): List<RuntimeHostSnapshot> {
        // The section header is two u16 fields and one u64 payload length.
        val payloadLimit = minOf(limits.maxSectionBytes, remaining - 12)
        var sectionBytes = 0L
        fun reserve(bytes: Long) {
            sectionBytes += bytes
            if (sectionBytes > payloadLimit) {
                throw SnapshotStateException(
                    "host state needs at least $sectionBytes payload bytes, " +
                        "section limit is ${limits.maxSectionBytes}, $remaining snapshot bytes remain",
                )
            }
        }

        fun checkDirectory(ids: List<String>) {
            if (ids.isEmpty()) return
            checkSectionCount(otherSections + 1, limits)
            if (ids.size > limits.maxHostParticipants) {
                throw SnapshotStateException(
                    "host participant count ${ids.size} exceeds limit ${limits.maxHostParticipants}",
                )
            }
            // Count, then a u16 name length and u64 payload length per participant.
            reserve(4L + ids.size * 10L)
            val seen = mutableSetOf<String>()
            val maximum = minOf(limits.maxHostParticipantIdBytes, 0xFFFF)
            ids.forEach { id ->
                val length = id.snapshotUtf8("host participant id").size
                if (id.isBlank() || '\u0000' in id || length > maximum) {
                    throw SnapshotStateException(
                        "host participant id '$id' is invalid or exceeds $maximum UTF-8 bytes",
                    )
                }
                if (!seen.add(id)) throw SnapshotStateException("duplicate host participant '$id'")
                reserve(length.toLong())
            }
        }

        fun checkPayload(id: String, size: Int) {
            if (size > limits.maxHostParticipantStateBytes) {
                throw SnapshotStateException(
                    "host participant '$id' state has $size bytes; limit is ${limits.maxHostParticipantStateBytes}",
                )
            }
            reserve(size.toLong())
        }

        if (supplied != null) {
            checkDirectory(supplied.map { it.participantId })
            supplied.forEach { checkPayload(it.participantId, it.size) }
            return supplied
        }
        return store.captureHostSnapshotState(instance, hooks, ::checkDirectory, ::checkPayload)
    }

    private data class ParsedHeader(
        val header: SnapshotHeader,
        val reader: SnapshotReader,
    )
}

// Only materialize individual slot labels for diagnostics and reference hooks.
// Non-indexed labels (e.g. nested conversions) already contain the complete path.
private fun valuePath(prefix: String, index: Int): String =
    if (index < 0) prefix else "$prefix $index"

private fun interface PayloadReader {
    fun copyInto(buffer: ByteArray, offset: Int, from: Int, length: Int)
}

private class SnapshotWriter(
    private val maximumSize: Long,
    private val maximumSectionSize: Long,
) {
    // Defer both detached and parked linear memories until the final size is known.
    private class Payload(
        val position: Int,
        val size: Int,
        val reader: PayloadReader,
    )

    private val payloads = mutableListOf<Payload>()
    private var payloadBytes = 0L
    private var buffer = ByteArray(minOf(256L, maximumSize).toInt())
    private var size = 0
    private val encodedSize: Long get() = size + payloadBytes
    val remaining: Long get() = maximumSize - encodedSize

    // Offsets always refer to the metadata buffer, independent of deferred payload sizes.
    fun mark(): Int = size

    // A standalone image is a ByteArray. Its addresses include any deferred memory payloads.
    fun absolutePosition(): Int = encodedSize.toInt().also { check(it.toLong() == encodedSize) }

    fun u8(value: Int) {
        require(value in 0..0xFF)
        ensure(1)
        buffer[size++] = value.toByte()
    }

    fun u16(value: Int) {
        ensure(2)
        patchU16(size, value)
        size += 2
    }

    fun patchU16(position: Int, value: Int) {
        require(value in 0..0xFFFF)
        repeat(2) { shift -> buffer[position + shift] = (value ushr (shift * 8)).toByte() }
    }

    fun writeAliases(aliases: Map<Int, Int>) {
        u32(aliases.size)
        for ((index, first) in aliases) {
            u32(index)
            u32(first)
        }
    }

    fun u32(value: Int) {
        if (value < 0) throw SnapshotStateException("cannot encode negative unsigned value $value")
        ensure(4)
        repeat(4) { shift -> buffer[size++] = (value ushr (shift * 8)).toByte() }
    }

    fun i32(value: Int) {
        ensure(4)
        repeat(4) { shift -> buffer[size++] = (value ushr (shift * 8)).toByte() }
    }

    fun i64(value: Long) = u64(value.toULong())

    fun u64(value: ULong) {
        ensure(8)
        repeat(8) { shift -> buffer[size++] = (value shr (shift * 8)).toByte() }
    }

    fun bytes(value: ByteArray) {
        ensure(value.size)
        value.copyInto(buffer, size)
        size += value.size
    }

    fun bytePayload(length: Int, copyInto: PayloadReader) {
        u64(length.toULong())
        rawPayload(length, copyInto)
    }

    fun rawPayload(length: Int, copyInto: PayloadReader) {
        if (length == 0) return
        checkSize(length)
        payloads += Payload(size, length, copyInto)
        payloadBytes += length
    }

    fun utf8U16(value: String, maximumBytes: Int, label: String) {
        val encoded = value.snapshotUtf8(label)
        if (encoded.size > maximumBytes || encoded.size > 0xFFFF) {
            throw SnapshotStateException(
                "$label has ${encoded.size} UTF-8 bytes; limit is ${minOf(maximumBytes, 0xFFFF)}",
            )
        }
        u16(encoded.size)
        bytes(encoded)
    }

    fun section(id: Int, body: SnapshotWriter.() -> Unit) {
        u16(id)
        u16(0)
        val lengthPosition = size
        u64(0uL)
        val payloadStart = encodedSize
        body()
        val payloadSize = encodedSize - payloadStart
        if (payloadSize > maximumSectionSize) {
            throw SnapshotStateException(
                "section $id has $payloadSize bytes; limit is $maximumSectionSize",
            )
        }
        patchU64(lengthPosition, payloadSize.toULong())
    }

    fun frames(
        frames: List<RuntimeFrameSnapshot>,
        externs: ExternEncoder,
        graph: SnapshotGraphEncoder,
        embedded: Boolean,
    ) {
        u32(frames.size)
        frames.forEachIndexed { frameIndex, frame ->
            u32(frame.functionIndex)
            u32(frame.stackBase)
            values(frame.locals(), "frame $frameIndex local", externs, graph)
            u32(frame.controls.size)
            frame.controls.forEach { control ->
                u8(control.kind.ordinal)
                u8(0)
                u16(0)
                u32(control.pc)
                u32(control.stackBase)
                u32(control.parameterCount)
                u32(control.resultCount)
                u32(control.labelArity)
                u32(control.bodyPath.size)
                control.bodyPath.forEach { step ->
                    u32(step.instructionIndex)
                    u8(step.branch.ordinal)
                    u8(0)
                    u16(0)
                    i32(step.branchIndex)
                }
                if (embedded) {
                    value(Value.Ref.Exn(control.caughtException), "suspended exception", externs, graph)
                }
            }
        }
    }

    fun values(values: List<Value>, prefix: String, externs: ExternEncoder, graph: SnapshotGraphEncoder) {
        u32(values.size)
        values.forEachIndexed { index, value -> value(value, prefix, externs, graph, index = index) }
    }

    fun value(
        value: Value,
        prefix: String,
        externs: ExternEncoder,
        graph: SnapshotGraphEncoder,
        nesting: Int = 0,
        index: Int = -1,
    ) {
        if (nesting != 0) graph.checkReferenceNesting(nesting, prefix)
        when (value) {
            is Value.I32 -> {
                u8(0)
                i32(value.v)
            }
            is Value.I64 -> {
                u8(1)
                i64(value.v)
            }
            is Value.F32 -> {
                u8(2)
                i32(value.v.toRawBits())
            }
            is Value.F64 -> {
                u8(3)
                i64(value.v.toRawBits())
            }
            is Value.V128 -> {
                if (value.bytes.size != 16) {
                    throw SnapshotStateException(
                        "${valuePath(prefix, index)} has a v128 payload of ${value.bytes.size} bytes; expected 16",
                    )
                }
                u8(4)
                bytes(value.bytes)
            }
            is Value.Ref.Func -> {
                val owner = graph.foreignOwner(value)
                if (owner == null) u8(5) else {
                    u8(14)
                    u32(owner)
                }
                i32(value.index)
            }
            is Value.Ref.Extern -> {
                u8(6)
                if (value.handle < 0) {
                    u8(0)
                } else {
                    u8(1)
                    val key = externs.key(value.handle)
                    u32(key.size)
                    bytes(key)
                }
            }
            is Value.Ref.I31 -> {
                u8(7)
                i32(value.value)
            }
            is Value.Ref.Host -> {
                // A guest-owned box refers to the same graph as an ordinary GC root.
                // Keep it separate from host objects, which still require rehydration keys.
                when (val guest = value.externalizedGuestOrNull()) {
                    is Value.Ref.I31 -> {
                        u8(12)
                        i32(guest.value)
                        return
                    }
                    is Value.Ref.Gc -> {
                        u8(13)
                        u32(graph.idOf(checkNotNull(guest.value), valuePath(prefix, index)))
                        return
                    }
                    null -> Unit
                    else -> throw SnapshotStateException(
                        "${valuePath(prefix, index)} contains an invalid externalized guest reference",
                    )
                }
                u8(8)
                val hostValue = value.value
                if (hostValue == null) {
                    u8(0)
                } else {
                    u8(1)
                    val key = externs.hostKey(hostValue)
                    u32(key.size)
                    bytes(key)
                }
            }
            is Value.Ref.Gc -> {
                u8(9)
                val objectValue = value.value
                if (objectValue == null) {
                    u8(0)
                } else {
                    u8(1)
                    u32(graph.idOf(objectValue, valuePath(prefix, index)))
                }
            }
            is Value.Ref.Cont -> {
                u8(15)
                val continuation = value.value
                u8(if (continuation == null) 0 else 1)
                if (continuation != null) u32(graph.idOf(continuation, valuePath(prefix, index)))
            }
            is Value.Ref.Exn -> {
                u8(10)
                val exception = value.value
                if (exception == null) {
                    u8(0)
                } else {
                    u8(1)
                    u32(graph.idOf(exception, valuePath(prefix, index)))
                }
            }
            is Value.Ref.AnyExtern -> {
                u8(11)
                value(
                    value.external,
                    "${valuePath(prefix, index)} converted externref",
                    externs,
                    graph,
                    nesting + 1,
                )
            }
        }
    }

    fun finish(destination: SnapshotBinary.Destination?): ByteArray {
        if (destination == null && payloads.isEmpty()) return buffer.copyOf(size)
        val sink = destination?.write
        if (sink != null) {
            writeChunks(sink)
            destination.written = encodedSize
            return ByteArray(0)
        }
        val output = destination?.bytes ?: ByteArray(encodedSize.toInt())
        var from = 0
        var to = destination?.offset ?: 0
        check(encodedSize <= output.size - to)
        for (payload in payloads) {
            buffer.copyInto(output, to, from, payload.position)
            to += payload.position - from
            from = payload.position
            payload.reader.copyInto(output, to, 0, payload.size)
            to += payload.size
        }
        buffer.copyInto(output, to, from, size)
        destination?.written = encodedSize
        return output
    }

    /** Payload offsets are always aligned to the element width, including 16-byte vectors. */
    private fun writeChunks(write: (ByteArray, Int, Int) -> Unit) {
        val chunk = MemoryInstance.STORAGE_BLOCK_BYTES
        val scratch = ByteArray(minOf(chunk, payloads.maxOfOrNull { it.size } ?: 0))
        var from = 0
        fun metadata(until: Int) {
            while (from < until) {
                val count = minOf(chunk, until - from)
                write(buffer, from, count)
                from += count
            }
        }
        for (payload in payloads) {
            metadata(payload.position)
            var copied = 0
            while (copied < payload.size) {
                val count = minOf(chunk, payload.size - copied)
                payload.reader.copyInto(scratch, 0, copied, count)
                write(scratch, 0, count)
                copied += count
            }
        }
        metadata(size)
    }

    fun patchU64(position: Int, value: ULong) {
        repeat(8) { shift ->
            buffer[position + shift] = (value shr (shift * 8)).toByte()
        }
    }

    private fun checkSize(additional: Int) {
        if (additional < 0 || encodedSize > maximumSize - additional) {
            throw SnapshotStateException(
                "encoded snapshot exceeds maximum size $maximumSize",
            )
        }
    }

    private fun ensure(additional: Int) {
        checkSize(additional)
        if (size > Int.MAX_VALUE - additional) throw SnapshotStateException("snapshot metadata exceeds Int range")
        val required = size + additional
        if (required <= buffer.size) return
        var capacity = maxOf(buffer.size, 1)
        while (capacity < required) {
            val doubled = capacity.toLong() * 2
            capacity = minOf(maximumSize, Int.MAX_VALUE.toLong(), maxOf(required.toLong(), doubled)).toInt()
            if (capacity < required) {
                throw SnapshotStateException(
                    "encoded snapshot exceeds maximum size $maximumSize",
                )
            }
        }
        buffer = buffer.copyOf(capacity)
    }
}

/** One bounded I/O window shared by the section directory and all payload readers. */
private class SnapshotInput(private val source: SnapshotSource) {
    val size = source.size
    val buffer = source.array ?: ByteArray(minOf(size, MemoryInstance.STORAGE_BLOCK_BYTES.toLong()).toInt())
    private var start = 0L
    private var end = source.array?.size?.toLong() ?: 0L

    /** The caller already checked the complete slice against its own section. */
    fun offset(at: Long, length: Int): Int {
        if (at < start || at > end - length) {
            val read = checkNotNull(source.readAt)
            val limit = minOf(buffer.size.toLong(), size - at).toInt()
            var done = 0
            while (done < limit) {
                val count = read(at + done, buffer, done, limit - done)
                if (count !in 1..limit - done) throw SnapshotFormatException("incomplete snapshot read at byte " + (at + done))
                done += count
            }
            start = at
            end = at + done
        }
        return (at - start).toInt()
    }

    operator fun get(at: Long): Byte = buffer[offset(at, 1)]
}

private class SnapshotReader(
    private val input: SnapshotInput,
    private var position: Long = 0,
    private val end: Long = input.size,
) {
    val remaining: Long get() = end - position

    private inline fun visit(length: Int, consume: (Int, Int, Int) -> Unit) {
        var done = 0
        while (done < length) {
            val count = minOf(length - done, input.buffer.size)
            consume(input.offset(position, count), done, count)
            position += count
            done += count
        }
    }

    fun numericArray(slots: ArrayObject, label: String) {
        val width = slots.storage.numericWidth
        val length = slots.size * width // bounded by the descriptor pass
        requireBytes(length, label)
        visit(length) { from, done, count ->
            slots.readBytes(input.buffer, from, done / width, count / width)
        }
    }

    fun u8(label: String): Int = readU8 { label }

    private inline fun readU8(label: () -> String): Int {
        requireBytes(1, label)
        return input[position++].toInt() and 0xFF
    }

    fun boolean(label: String): Boolean = when (val value = u8(label)) {
        0 -> false
        1 -> true
        else -> throw SnapshotFormatException("$label has invalid boolean value $value at byte ${position - 1}")
    }

    fun u16(label: String): Int {
        requireBytes(2, label)
        var value = 0
        repeat(2) { shift ->
            value = value or ((input[position++].toInt() and 0xFF) shl (shift * 8))
        }
        return value
    }

    fun u32(label: String): UInt = readU32 { label }

    private inline fun readU32(label: () -> String): UInt {
        requireBytes(4, label)
        var value = 0u
        repeat(4) { shift ->
            value = value or ((input[position++].toUInt() and 0xFFu) shl (shift * 8))
        }
        return value
    }

    fun int(label: String): Int {
        val value = u32(label)
        if (value > Int.MAX_VALUE.toUInt()) {
            throw SnapshotFormatException("$label $value exceeds Int.MAX_VALUE")
        }
        return value.toInt()
    }

    fun i32(label: String): Int = u32(label).toInt()

    private fun i31(label: String): Value.Ref.I31 {
        val integer = i32(label)
        if (integer !in -0x4000_0000..0x3fff_ffff) {
            throw SnapshotFormatException("$label contains a non-canonical i31")
        }
        return Value.Ref.I31(integer)
    }

    fun u64(label: String): ULong = readU64 { label }

    private inline fun readU64(label: () -> String): ULong {
        requireBytes(8, label)
        var value = 0uL
        repeat(8) { shift ->
            value = value or ((input[position++].toULong() and 0xFFuL) shl (shift * 8))
        }
        return value
    }

    fun i64(label: String): Long = u64(label).toLong()

    fun limit(label: String): Long = i64("maximum $label").also {
        if (it < 0L) throw SnapshotFormatException("negative $label limit")
    }

    fun length(label: String, maximum: Int): Int = length(label, maximum.toLong()).toInt()

    fun length(label: String, maximum: Long): Long {
        val value = u64(label)
        if (value > maximum.toULong()) {
            throw SnapshotFormatException("$label $value exceeds limit $maximum")
        }
        if (value > remaining.toULong()) {
            throw SnapshotFormatException(
                "$label $value exceeds remaining $remaining bytes at byte $position",
            )
        }
        return value.toLong()
    }

    fun count(label: String, maximum: Int, minimumEncodedBytes: Int): Int {
        val count = int("$label count")
        if (count > maximum) {
            throw SnapshotFormatException("$label count $count exceeds limit $maximum")
        }
        if (minimumEncodedBytes > 0 && count.toLong() * minimumEncodedBytes > remaining) {
            throw SnapshotFormatException(
                "$label count $count cannot fit in remaining $remaining bytes",
            )
        }
        return count
    }

    fun memory(
        length: Int,
        label: String,
        readMemory: ((Int, Int) -> RuntimeMemorySnapshot)? = null,
    ): RuntimeMemorySnapshot {
        requireBytes(length, label)
        if (length > input.buffer.size) return RuntimeMemorySnapshot(bytes(length, label))
        val offset = input.offset(position, length)
        val result = readMemory?.invoke(offset, offset + length)
            ?: RuntimeMemorySnapshot(input.buffer, offset, offset + length)
        position += length
        return result
    }

    fun bytes(length: Int, label: String): ByteArray {
        requireBytes(length, label)
        val result = ByteArray(length)
        visit(length) { from, done, count ->
            input.buffer.copyInto(result, done, from, from + count)
        }
        return result
    }

    fun utf8U16(maximumBytes: Int, label: String): String {
        val length = u16("$label length")
        if (length > maximumBytes) {
            throw SnapshotFormatException("$label length $length exceeds limit $maximumBytes")
        }
        requireBytes(length, label)
        val offset = input.offset(position, length)
        position += length
        return try {
            input.buffer.decodeToString(offset, offset + length, throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            throw SnapshotFormatException("$label is not valid UTF-8", failure)
        }
    }

    fun slice(length: Long, label: String): SnapshotReader {
        requireBytes(length, label)
        val result = SnapshotReader(input, position, position + length)
        position += length
        return result
    }

    fun skip(length: Long, label: String) {
        requireBytes(length, label)
        position += length
    }

    // The target gives a canonical ordering and bounds the scan. Never allocate
    // a map from a count supplied by a snapshot.
    fun requireAliases(kind: String, expected: Map<Int, Int>) {
        if (int("alias count") != expected.size) {
            throw SnapshotStateException("imported $kind aliases differ from the snapshot")
        }
        for ((index, first) in expected) {
            if (int("alias index") != index || int("alias target") != first) {
                throw SnapshotStateException("imported $kind alias at $index differs from the snapshot")
            }
        }
    }

    fun requireEof(label: String) {
        if (remaining != 0L) {
            throw SnapshotFormatException(
                "$label has $remaining trailing bytes at byte $position",
            )
        }
    }

    fun value(
        prefix: String,
        externs: ExternDecoder,
        graph: DecodedGraph,
        limits: SnapshotLimits,
        index: Int = -1,
    ): Value {
        val tag = readU8 { "${valuePath(prefix, index)} value tag" }
        when (tag) {
            0 -> return Value.I32(readU32 { "${valuePath(prefix, index)} i32" }.toInt())
            1 -> return Value.I64(readU64 { "${valuePath(prefix, index)} i64" }.toLong())
            2 -> {
                val value = Float.fromBits(readU32 { "${valuePath(prefix, index)} f32" }.toInt())
                return Value.F32(value)
            }
            3 -> {
                val value = Double.fromBits(readU64 { "${valuePath(prefix, index)} f64" }.toLong())
                return Value.F64(value)
            }
            5 -> {
                val functionIndex = readU32 { "${valuePath(prefix, index)} funcref" }.toInt()
                if (functionIndex < -1) {
                    throw SnapshotFormatException(
                        "${valuePath(prefix, index)} has invalid function index $functionIndex",
                    )
                }
                return if (functionIndex == -1) Value.NULL_FUNC else Value.Ref.Func(functionIndex)
            }
        }
        val path = valuePath(prefix, index)
        return when (tag) {
            4 -> Value.V128(bytes(16, "$path v128"))
            6, 8 -> opaqueReference(tag, path, externs, limits)
            7 -> i31("$path i31ref")
            9 -> {
                if (!boolean("$path GC reference presence")) {
                    Value.NULL_GC
                } else {
                    Value.Ref.Gc(graph.gc(int("$path GC object id"), path))
                }
            }
            10 -> {
                if (!boolean("$path exception reference presence")) {
                    Value.NULL_EXN
                } else {
                    Value.Ref.Exn(graph.exception(int("$path exception id"), path))
                }
            }
            11 -> {
                val nested = "$path converted externref"
                if (limits.maxReferenceNesting == 0) {
                    throw SnapshotFormatException("$nested reference nesting 1 exceeds limit 0")
                }
                // A conversion contains exactly one opaque externref. Never recurse
                // into a second conversion, even if a caller raises the nesting limit.
                val external = opaqueReference(u8("$nested value tag"), nested, externs, limits)
                graph.hasConvertedRefs = true
                try {
                    Value.Ref.AnyExtern(external)
                } catch (cause: IllegalArgumentException) {
                    throw SnapshotFormatException("$nested requires a non-null opaque host reference", cause)
                }
            }
            12 -> {
                graph.hasExternalizedGuestRefs = true
                i31("$path externalized i31").externalizeAny()
            }
            13 -> {
                graph.hasExternalizedGuestRefs = true
                Value.Ref.Gc(graph.gc(int("$path externalized GC object id"), path)).externalizeAny()
            }
            14 -> {
                val member = int("$path function owner")
                val owner = graph.component?.instances?.getOrNull(member)
                    ?: throw SnapshotFormatException("$path has unknown component owner $member")
                val index = int("$path function index")
                if (index >= owner.functionCount) throw SnapshotFormatException("$path has unknown function $index")
                Value.Ref.Func(index, owner)
            }
            15 -> if (boolean("$path continuation reference presence")) {
                Value.Ref.Cont(graph.continuation(int("$path continuation id"), path))
            } else Value.NULL_CONT
            else -> throw SnapshotFormatException("$path has unknown value tag $tag")
        }
    }

    private fun opaqueReference(
        tag: Int,
        path: String,
        externs: ExternDecoder,
        limits: SnapshotLimits,
    ): Value.Ref {
        val label = when (tag) {
            6 -> "$path externref"
            8 -> "$path host externref"
            else -> throw SnapshotFormatException("$path has invalid tag $tag")
        }
        if (!boolean("$label presence")) return if (tag == 6) Value.NULL_EXTERN else Value.Ref.Host(null)
        val keyLength = int("$label key length")
        if (keyLength > limits.maxExternKeyBytes) {
            throw SnapshotFormatException("$label key length $keyLength exceeds limit ${limits.maxExternKeyBytes}")
        }
        val key = bytes(keyLength, "$label key")
        return if (tag == 6) {
            Value.Ref.Extern(externs.rehydrate(key, path))
        } else {
            Value.Ref.Host(externs.rehydrateHost(key, path))
        }
    }

    private fun requireBytes(length: Int, label: String) = requireBytes(length.toLong()) { label }

    private fun requireBytes(length: Long, label: String) = requireBytes(length) { label }

    private inline fun requireBytes(length: Long, label: () -> String) {
        if (length < 0 || length > remaining) {
            throw SnapshotFormatException(
                "truncated ${label()} at byte $position: need $length bytes, have $remaining",
            )
        }
    }
}

/** Assign stable ids by identity, publishing every shell before traversing its edges. */
private class SnapshotGraphEncoder(
    private val instance: Instance,
    private val externs: ExternEncoder,
    private val limits: SnapshotLimits,
    private val component: ComponentHeap?,
) {
    private val nodes = mutableListOf<GuestHeapNode>()
    private val continuations by lazy(LazyThreadSafetyMode.NONE) {
        mutableMapOf<GuestContinuation, RuntimeContinuationSnapshot>()
    }
    private var frameCount = 0
    private val ids = component?.encoded ?: mutableMapOf<GuestHeapNode, Int>()

    private var context = instance

    fun foreignOwner(value: Value.Ref.Func): Int? {
        val owner = value.owner ?: return null
        if (owner === context) return null
        return component?.owners?.index(owner)
            ?: throw SnapshotStateException("function in a different instance outside the snapshot graph")
    }

    private val canonicalTagIndex by lazy(LazyThreadSafetyMode.NONE) {
        buildMap<TagInstance, Int> {
            for (i in instance.tags.indices.reversed()) put(instance.tags[i], i)
        }
    }
    private var heapValueCount = 0L
    private var heapBytes = 0L

    val nodeCount: Int get() = nodes.size
    var hasConvertedRefs: Boolean = false
        private set
    var hasExternalizedGuestRefs: Boolean = false
        private set

    fun scan(state: RuntimeStoreSnapshot) {
        frameCount = state.frames.size
        state.instance.tables.forEachIndexed { tableIndex, table ->
            scanValues(table.values(), "table $tableIndex element")
        }
        scanValues(state.instance.globals(), "global")
        scanValues(state.valueStack(), "value stack slot")
        state.frames.forEachIndexed { frameIndex, frame ->
            scanValues(frame.locals(), "frame $frameIndex local")
            frame.controls.forEachIndexed { controlIndex, control ->
                control.caughtException?.let { exception ->
                    scanValue(
                        Value.Ref.Exn(exception),
                        "frame $frameIndex control $controlIndex caught exception",
                        0,
                    )
                }
            }
        }
        state.pendingImport?.let { scanValues(it.arguments(), "pending import argument") }

        for ((segmentIndex, segment) in state.instance.elementValues) {
            scanValues(segment.values(), "element segment $segmentIndex slot")
        }

        var nodeIndex = 0
        while (nodeIndex < nodes.size) {
            val prefix = "heap node $nodeIndex value"
            when (val node = nodes[nodeIndex]) {
                is GuestContinuation -> {
                    var slot = 0
                    continuations.getValue(node).visitValues { scanValue(it, prefix, 0, slot++) }
                }
                is GuestException -> scanValues(node.arguments, prefix)
                is StructObject -> {
                    node.visitReferences { i, ref -> scanValue(ref, prefix, 0, i) }
                    node.descriptor?.let { scanValue(it, "heap node $nodeIndex descriptor", 0) }
                }
                is ArrayObject -> if (!node.isNumeric) {
                    for (i in node.indices) scanValue(node[i], prefix, 0, i)
                }
            }
            nodeIndex++
        }
        component?.nodes?.addAll(nodes)
    }

    fun idOf(node: GuestHeapNode, path: String): Int =
        ids[node] ?: throw SnapshotStateException("$path refers to an unreachable heap node")

    fun checkReferenceNesting(nesting: Int, path: String) {
        if (nesting > limits.maxReferenceNesting) {
            throw SnapshotStateException(
                "$path reference nesting $nesting exceeds limit ${limits.maxReferenceNesting}",
            )
        }
    }

    fun writeTo(writer: SnapshotWriter) {
        writer.u32(nodes.size)
        nodes.forEach { node ->
            writer.u8(when (node) {
                is StructObject -> 0
                is ArrayObject -> 1
                is GuestException -> 2
                is GuestContinuation -> 3
            })
            // Each embedded member needs over 128 bytes even with empty storage.
            // A ByteArray graph therefore fits a 24-bit index. Core reserves these bytes as zero.
            val member = component?.owners?.let { it.index(it.source(node)) } ?: 0
            writer.u8(member and 0xFF)
            writer.u16(member ushr 8)
            writer.u32(when (node) {
                is GcObject -> node.typeIndex
                is GuestContinuation -> node.typeIndex
                is GuestException -> component?.owners?.tagIndex(node) ?: canonicalTagIndex.getValue(node.tag)
            })
            writer.u32(node.size)
        }
        nodes.forEachIndexed { nodeIndex, node ->
            // Compact function references in a payload use the allocating member's index space.
            context = component?.owners?.source(node) ?: instance
            if (node is GuestContinuation) {
                val state = continuations.getValue(node)
                val entry = state.entry
                when {
                    entry != null -> {
                        writer.u8(1)
                        writer.values(state.bound, "bound argument", externs, this)
                        writer.value(entry, "continuation entry", externs, this)
                    }
                    state.frames.isNotEmpty() -> {
                        writer.u8(if (state.frameMembers == null) 2 else 3)
                        writer.values(state.bound, "bound argument", externs, this)
                        writer.values(state.values, "suspended operand", externs, this)
                        writer.frames(state.frames, externs, this, embedded = true)
                        state.frameMembers?.forEach(writer::u32)
                    }
                    else -> writer.u8(0)
                }
            } else if (node is ArrayObject && node.isNumeric) {
                val size = node.size.toLong() * node.storage.numericWidth
                if (size > writer.remaining || size > Int.MAX_VALUE) {
                    throw SnapshotStateException("heap node $nodeIndex exceeds snapshot size limit")
                }
                writer.rawPayload(size.toInt(), node::writeSnapshotBytes)
            } else {
                val prefix = "heap node $nodeIndex value"
                for (i in node.indices) writer.value(node[i], prefix, externs, this, index = i)
                if (node is StructObject && node.hasDescriptor) {
                    writer.value(checkNotNull(node.descriptor), "heap node $nodeIndex descriptor", externs, this)
                }
            }
        }
        context = instance
    }

    private fun scanValues(values: List<Value>, prefix: String) {
        values.forEachIndexed { index, value ->
            if (value is Value.Ref) scanValue(value, prefix, 0, index)
        }
    }

    private fun scanValue(value: Value, prefix: String, nesting: Int, index: Int = -1) {
        if (nesting != 0) checkReferenceNesting(nesting, prefix)
        when (value) {
            is Value.Ref.Func -> {
                if (value.owner !== instance && value.owner != null) foreignOwner(value)
                if (value.index < -1 || value.index >= (value.owner ?: instance).functionCount) {
                    throw SnapshotStateException(
                        "${valuePath(prefix, index)} refers to unknown function ${value.index}",
                    )
                }
            }
            is Value.Ref.Extern -> if (value.handle >= 0) externs.scan(value, valuePath(prefix, index))
            is Value.Ref.Host -> {
                val guest = value.externalizedGuestOrNull()
                if (guest == null) {
                    if (value.value != null) externs.scan(value, valuePath(prefix, index))
                } else {
                    hasExternalizedGuestRefs = true
                    if (guest is Value.Ref.Gc) addGc(checkNotNull(guest.value), valuePath(prefix, index))
                }
            }
            is Value.Ref.Gc -> value.value?.let { addGc(it, valuePath(prefix, index)) }
            is Value.Ref.Exn -> value.value?.let { addException(it, valuePath(prefix, index)) }
            is Value.Ref.Cont -> value.value?.let { addContinuation(it, valuePath(prefix, index)) }
            is Value.Ref.AnyExtern -> {
                hasConvertedRefs = true
                scanValue(value.external, "${valuePath(prefix, index)} converted externref", nesting + 1)
            }
            else -> Unit
        }
    }

    private fun addGc(objectValue: GcObject, path: String) {
        if (objectValue in ids) return
        ensureNodeCapacity(path)
        val owner = component?.owners?.source(objectValue) ?: instance
        if (!objectValue.belongsTo(owner)) {
            throw SnapshotStateException(
                "$path contains a GC object owned by another or detached instance",
            )
        }
        val definition = owner.module.types.getOrNull(objectValue.typeIndex)
        when (objectValue) {
            is StructObject -> {
                if (definition !is StructType || !objectValue.hasLayoutOf(definition)) {
                    throw SnapshotStateException(
                        "$path GC object type ${objectValue.typeIndex} is not a struct",
                    )
                }
                heapBytes += GcHeapCost.struct(definition)
            }
            is ArrayObject -> {
                if (objectValue.size > instance.store.config.limits.maxGcArrayElements) {
                    throw SnapshotStateException("$path exceeds the per-array element limit")
                }
                if (definition !is ArrayType || definition.field.storage != objectValue.storage) {
                    throw SnapshotStateException(
                        "$path GC object type ${objectValue.typeIndex} is not an array",
                    )
                }
                heapBytes += GcHeapCost.array(definition.field.storage, objectValue.size)
            }
        }
        addHeapValues(objectValue.size, path)
        if (objectValue is StructObject && objectValue.hasDescriptor) addHeapValues(1, path)
        ids[objectValue] = ids.size
        nodes += objectValue
    }

    private fun addContinuation(node: GuestContinuation, path: String) {
        if (node in ids) return
        ensureNodeCapacity(path)
        val state = node.snapshot(component?.owners?.source(node) ?: instance, component?.owners)
        val policy = instance.store.config.limits
        if (state.values.size > minOf(limits.maxValues, policy.maxValueStackSlots) ||
            state.bound.size > limits.maxValues || state.frames.size > limits.maxFrames - frameCount
        ) throw SnapshotStateException("$path exceeds continuation stack limits")
        SnapshotBinary.checkFrameLimits(state.frames, limits, policy)
        frameCount += state.frames.size
        heapBytes += state.heapBytes
        addHeapValues(state.size, path)
        continuations[node] = state
        ids[node] = ids.size
        nodes += node
    }

    private fun addException(exception: GuestException, path: String) {
        if (exception in ids) return
        ensureNodeCapacity(path)
        val identityIndex = component?.owners?.tagIndex(exception) ?: canonicalTagIndex[exception.tag] ?:
            throw SnapshotStateException(
                "$path contains an exception with a tag outside the snapshotted instance",
            )
        val thrownIndex = exception.tagIndex
        if (component == null && thrownIndex != null && instance.tags.getOrNull(thrownIndex) !== exception.tag) {
            throw SnapshotStateException(
                "$path exception tag index ${exception.tagIndex} disagrees with nominal tag " +
                    "identity $identityIndex",
            )
        }
        heapBytes += GcHeapCost.exception(exception.arguments.size)
        addHeapValues(exception.arguments.size, path)
        ids[exception] = ids.size
        nodes += exception
    }

    private fun ensureNodeCapacity(path: String) {
        if (nodes.size >= limits.maxHeapObjects) {
            throw SnapshotStateException(
                "$path makes the heap graph exceed ${limits.maxHeapObjects} objects",
            )
        }
    }

    private fun addHeapValues(count: Int, path: String) {
        if (heapBytes > instance.store.config.limits.maxGcHeapBytes) {
            throw SnapshotStateException("$path exceeds the guest heap limit")
        }
        if (count < 0 || heapValueCount > limits.maxHeapValues.toLong() - count.toLong()) {
            throw SnapshotStateException(
                "$path makes the heap graph exceed ${limits.maxHeapValues} values",
            )
        }
        heapValueCount += count
    }
}

private class DecodedGraph(
    private val nodes: List<GuestHeapNode>,
    val component: ComponentHeap?,
) {
    var hasExternalizedGuestRefs: Boolean = false
    var hasConvertedRefs: Boolean = false

    var parkedFrames: Int = 0

    fun continuation(id: Int, path: String): GuestContinuation = nodes.getOrNull(id) as? GuestContinuation
        ?: throw SnapshotFormatException("$path heap node $id is not a continuation")

    fun gc(id: Int, path: String): GcObject {
        val node = nodes.getOrNull(id)
            ?: throw SnapshotFormatException("$path refers to unknown heap node $id")
        return node as? GcObject
            ?: throw SnapshotFormatException("$path heap node $id is not a GC object")
    }

    fun exception(id: Int, path: String): GuestException {
        val node = nodes.getOrNull(id)
            ?: throw SnapshotFormatException("$path refers to unknown heap node $id")
        return node as? GuestException
            ?: throw SnapshotFormatException("$path heap node $id is not an exception")
    }

}

internal expect fun hostIdentityHash(value: Any): Int

// A host object can define arbitrary equality and hashing. Neither participates in ref identity.
@InternalKwasmApi
public class HostIdentity(private val value: Any) {
    override fun hashCode(): Int = hostIdentityHash(value)
    override fun equals(other: Any?): Boolean = other is HostIdentity && value === other.value
}

private class ExternEncoder(
    private val hooks: SnapshotHooks?,
    private val limits: SnapshotLimits,
) {
    private val keys = mutableMapOf<Int, ByteArray>()
    private val attempted = mutableSetOf<Int>()
    private val hostEntries = HashMap<HostIdentity, ByteArray?>()
    private val missing = mutableListOf<String>()
    private var missingCount = 0

    val hasExternRefs: Boolean
        get() = attempted.isNotEmpty() || hostEntries.isNotEmpty()
    val hasHostExternRefs: Boolean get() = hostEntries.isNotEmpty()

    fun scan(value: Value, path: String) {
        when (value) {
            is Value.Ref.Extern -> scanHandle(value.handle, path)
            is Value.Ref.Host -> value.value?.let { scanHost(it, path) }
            else -> Unit
        }
    }

    fun key(handle: Int): ByteArray =
        keys[handle]
            ?: throw SnapshotStateException("externref handle $handle was not externalized")

    fun hostKey(value: Any): ByteArray =
        hostEntries[HostIdentity(value)]
            ?: throw SnapshotStateException("host externref was not externalized")

    fun throwIfMissing() {
        if (missingCount == 0) return
        val suffix = if (missingCount > missing.size) {
            " (and ${missingCount - missing.size} more)"
        } else {
            ""
        }
        throw SnapshotStateException(
            "SnapshotHooks did not externalize $missingCount externref(s): " +
                missing.joinToString() + suffix,
        )
    }

    private fun scanHandle(handle: Int, path: String) {
        if (handle < 0 || !attempted.add(handle)) return
        val key = hooks?.externalizeExternRef(handle)
        if (key == null) {
            missing(path, "handle $handle")
            return
        }
        checkKey(key, path)
        keys[handle] = key.copyOf()
    }

    private fun scanHost(value: Any, path: String) {
        val identity = HostIdentity(value)
        if (hostEntries.containsKey(identity)) return
        val key = hooks?.externalizeHostExternRef(value)
        if (key == null) {
            hostEntries[identity] = null
            missing(path, "host object ${value::class.simpleName ?: "unknown"}")
            return
        }
        checkKey(key, path)
        hostEntries[identity] = key.copyOf()
    }

    private fun checkKey(key: ByteArray, path: String) {
        if (key.size > limits.maxExternKeyBytes) {
            throw SnapshotStateException(
                "$path externalization key has ${key.size} bytes; " +
                    "limit is ${limits.maxExternKeyBytes}",
            )
        }
    }

    private fun missing(path: String, detail: String) {
        missingCount++
        if (missing.size < 64) missing += "$path ($detail)"
    }
}

// SnapshotReader.bytes creates a private copy. Hooks receive their own copies so
// a host may mutate its input without changing the map key.
private class ExternKey(private val bytes: ByteArray) {
    private val hash = bytes.contentHashCode()

    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean = other is ExternKey && bytes.contentEquals(other.bytes)
}

private class ExternDecoder(private val hooks: SnapshotHooks?) {
    private val handleEntries = HashMap<ExternKey, Int>()
    private val hostEntries = HashMap<ExternKey, Any>()
    private val missing = mutableListOf<String>()
    private var missingCount = 0

    val hasExternRefs: Boolean get() = handleEntries.isNotEmpty() || hostEntries.isNotEmpty()
    val hasHostExternRefs: Boolean get() = hostEntries.isNotEmpty()

    fun rehydrate(key: ByteArray, path: String): Int {
        val owned = ExternKey(key)
        handleEntries[owned]?.let { return it }
        val handle = hooks?.rehydrateExternRef(key.copyOf())
        if (handle == null || handle < 0) {
            recordMissing(path, key)
            handleEntries[owned] = 0
            return 0
        }
        handleEntries[owned] = handle
        return handle
    }

    fun rehydrateHost(key: ByteArray, path: String): Any {
        val owned = ExternKey(key)
        hostEntries[owned]?.let { return it }
        val value = hooks?.rehydrateHostExternRef(key.copyOf())
        if (value == null) {
            recordMissing(path, key)
            val placeholder = MissingHostExtern
            hostEntries[owned] = placeholder
            return placeholder
        }
        hostEntries[owned] = value
        return value
    }

    fun throwIfMissing() {
        if (missingCount == 0) return
        val suffix = if (missingCount > missing.size) {
            " (and ${missingCount - missing.size} more)"
        } else {
            ""
        }
        throw SnapshotStateException(
            "SnapshotHooks did not rehydrate $missingCount externref(s): " +
                missing.joinToString() + suffix,
        )
    }

    private fun recordMissing(path: String, key: ByteArray) {
        missingCount++
        if (missing.size < 64) {
            missing += "$path (key ${key.hexPreview()})"
        }
    }

    private object MissingHostExtern
}

private fun ByteArray.hexPreview(): String {
    val alphabet = "0123456789abcdef"
    val shown = minOf(size, 16)
    return buildString(shown * 2 + 3) {
        repeat(shown) { index ->
            val value = this@hexPreview[index].toInt() and 0xFF
            append(alphabet[value ushr 4])
            append(alphabet[value and 0x0F])
        }
        if (size > shown) append("...")
    }
}
