package io.heapy.kwasm.tck

import io.heapy.kwasm.ArrayObject
import io.heapy.kwasm.Instance
import io.heapy.kwasm.InstantiationFailure
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.TrapKind
import io.heapy.kwasm.UncaughtWasmException
import io.heapy.kwasm.UnhandledWasmSuspension
import io.heapy.kwasm.StructObject
import io.heapy.kwasm.Value
import io.heapy.kwasm.WasmTrap
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.HeapType
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.RefType
import io.heapy.kwasm.binary.ValType
import io.heapy.kwasm.binary.WasmDecodeException
import io.heapy.kwasm.isNullRef
import io.heapy.kwasm.wat.WatComposer
import io.heapy.kwasm.wat.WatException
import kotlin.coroutines.cancellation.CancellationException

/** Supplies `.wasm` assets named by a `wast2json` manifest. */
public fun interface TckAssetLoader {
    public fun load(filename: String): ByteArray
}

public enum class TckOutcome { Passed, Failed, Excluded }

public data class TckCommandResult(
    public val line: Int,
    public val command: String,
    public val outcome: TckOutcome,
    public val detail: String? = null,
    public val exclusion: TckExclusion? = null,
)

public data class TckReport(
    public val sourceFilename: String,
    public val results: List<TckCommandResult>,
) {
    public val passed: Int get() = results.count { it.outcome == TckOutcome.Passed }
    public val failed: Int get() = results.count { it.outcome == TckOutcome.Failed }
    public val excluded: Int get() = results.count { it.outcome == TckOutcome.Excluded }

    public fun requireSuccess() {
        if (failed == 0) return
        val failures = results.filter { it.outcome == TckOutcome.Failed }
        throw TckRunException(
            buildString {
                append("$sourceFilename: $failed TCK command(s) failed")
                failures.take(20).forEach { failure ->
                    append("\n  line ${failure.line} ${failure.command}: ${failure.detail}")
                }
            },
            this,
        )
    }
}

public class TckRunException(message: String, public val report: TckReport) : AssertionError(message)

private class TckAssertionFailure(message: String) : AssertionError(message)

/**
 * Executes the stateful command stream emitted by WABT.
 *
 * The runner deliberately records failures rather than relying on a particular
 * Kotlin test framework, so the exact same harness runs on JVM and Native.
 */
public class WastRunner(
    private val assets: TckAssetLoader,
    private val exclusions: TckExclusions = TckExclusions.Empty,
    private val storeFactory: (() -> Store)? = null,
    private val failFast: Boolean = false,
    private val features: ModuleFeatures = ModuleFeatures(),
    private val prepareModule: ((Module, Store) -> Unit)? = null,
) {
    public suspend fun run(script: WastScript): TckReport {
        val threaded = script.commands.any { it is WastCommand.Thread }
        val store = storeFactory?.invoke() ?: if (threaded) {
            Store(StoreConfig(fuelEnabled = true, initialFuel = Long.MAX_VALUE))
        } else Store()
        return try {
            val workers = if (threaded) ScriptThreads(store) else null
            ScriptModules(store).runScript(script, workers)
        } finally {
            store.cancel()
        }
    }

    private suspend fun ScriptModules.runScript(script: WastScript, workers: ScriptThreads?): TckReport {
        val results = mutableListOf<TckCommandResult>()
        for (command in script.commands) {
            val commandName = command.commandName()
            val exclusion = exclusions.find(script.sourceFilename, command.line)
            if (exclusion != null) {
                results += TckCommandResult(
                    command.line,
                    commandName,
                    TckOutcome.Excluded,
                    "excluded by ${exclusion.feature}: ${exclusion.issueUrl}",
                    exclusion,
                )
                continue
            }
            try {
                execute(command, workers)
                results += TckCommandResult(command.line, commandName, TckOutcome.Passed)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                results += TckCommandResult(
                    command.line,
                    commandName,
                    TckOutcome.Failed,
                    throwable.message ?: throwable::class.simpleName ?: "unknown failure",
                )
                if (failFast) break
            }
        }
        if (results.none { it.outcome == TckOutcome.Failed }) workers?.finish()
        return TckReport(script.sourceFilename, results)
    }

    private suspend fun ScriptModules.execute(command: WastCommand, workers: ScriptThreads?) {
        fun define(name: String?, filename: String, text: Boolean = false): Module {
            val module = decode(filename, text)
            definitions[null] = module
            if (name != null) definitions[name.removePrefix("$")] = module
            return module
        }

        suspend fun instantiate(name: String?, module: Module) {
            val instance = instantiateForScript(module)
            instance.runStart()
            installInstance(name, instance)
        }

        when (command) {
            is WastCommand.Thread -> checkNotNull(workers).start(this, command) { nested ->
                execute(nested, workers)
            }
            is WastCommand.Wait -> checkNotNull(workers).join(this, command.thread)
            is WastCommand.Module -> instantiate(command.name, define(command.name, command.filename, command.moduleType == "text"))
            is WastCommand.ModuleDefinition -> define(command.name, command.filename)
            is WastCommand.ModuleInstance -> {
                val module = definitions[command.module?.removePrefix("$")]
                    ?: throw LinkException("unknown module definition '${command.module}'")
                instantiate(command.instance, module)
            }
            is WastCommand.Register -> register(command.alias, command.name)
            is WastCommand.Action -> executeAction(command.action, workers)
            is WastCommand.AssertReturn -> {
                val actual = executeAction(command.action, workers)
                if (command.either.isEmpty()) assertValues(command.expected, actual)
                else if (!command.matchesAlternative(actual)) {
                    throw TckAssertionFailure("expected any of ${command.either}, got $actual")
                }
            }
            is WastCommand.AssertTrap -> expectFailure<WasmTrap>(command.text) {
                executeAction(command.action, workers)
            }
            is WastCommand.AssertExhaustion -> {
                val failure = captureFailure { executeAction(command.action, workers) }
                val trap = failure as? WasmTrap
                    ?: throw TckAssertionFailure("expected exhaustion, got ${failure.describe()}")
                val exhaustionKind = when (trap.kind) {
                    TrapKind.CALL_STACK_EXHAUSTED, TrapKind.STACK_EXHAUSTED, TrapKind.OUT_OF_FUEL -> true
                    else -> false
                }
                if (!exhaustionKind || !messageMatches(trap, command.text)) {
                    throw TckAssertionFailure("expected exhaustion '${command.text}', got ${trap.message}")
                }
            }
            is WastCommand.AssertSuspension -> {
                val failure = captureFailure { executeAction(command.action, workers) }
                if (failure !is UnhandledWasmSuspension) {
                    throw TckAssertionFailure("expected unhandled guest suspension, got ${failure.describe()}")
                }
            }
            is WastCommand.AssertException -> {
                val failure = captureFailure { executeAction(command.action, workers) }
                if (failure !is UncaughtWasmException) {
                    throw TckAssertionFailure("expected uncaught guest exception, got ${failure.describe()}")
                }
                if (command.text != null && !messageMatches(failure, command.text)) {
                    throw TckAssertionFailure("expected '${command.text}', got '${failure.message}'")
                }
            }
            is WastCommand.AssertMalformed -> {
                if (command.moduleType == "text") {
                    assertMalformedText(assets.load(command.filename))
                } else {
                    val failure = captureFailure { decode(command.filename) }
                    if (failure !is WasmDecodeException) {
                        throw TckAssertionFailure("expected malformed binary, got ${failure.describe()}")
                    }
                }
            }
            is WastCommand.AssertInvalid -> {
                val failure = captureFailure { decode(command.filename) }
                if (failure !is InvalidModule) {
                    throw TckAssertionFailure("expected invalid module, got ${failure.describe()}")
                }
            }
            is WastCommand.AssertUnlinkable -> {
                val module = decode(command.filename)
                val failure = captureFailure { instantiateForScript(module) }
                if (failure !is LinkException) {
                    throw TckAssertionFailure("expected unlinkable module, got ${failure.describe()}")
                }
                // Compare the failed binding, independent of the wording of a linker diagnostic.
                val moduleName = failure.importModule
                val field = failure.importName
                val missing = moduleName == null || field == null || !linker.isDefined(moduleName, field)
                val matched = when (command.text.normalizeDiagnostic()) {
                    "unknown import" -> missing
                    "incompatible import", "incompatible import type" -> !missing
                    else -> false
                }
                if (!matched || failure.importModule == null || failure.importName == null) {
                    throw TckAssertionFailure("expected '${command.text}', got ${failure.describe()}")
                }
            }
            is WastCommand.AssertUninstantiable -> {
                val module = decode(command.filename)
                val failure = captureFailure {
                    val instance = instantiateForScript(module)
                    instance.runStart()
                }
                val trap = when (failure) {
                    is WasmTrap -> failure
                    is InstantiationFailure -> failure.cause as? WasmTrap
                    else -> null
                }
                if (trap == null || !messageMatches(trap, command.text)) {
                    throw TckAssertionFailure("expected initialization trap '${command.text}', got ${failure.describe()}")
                }
            }
        }
    }

    private fun decode(filename: String, text: Boolean = false): Module =
        assets.decodeSpecModule(filename, text, features)

    private fun ScriptModules.instantiateForScript(module: Module): Instance {
        // Validate the full address space but never allocate these theoretical maxima.
        if (module.memories.any { it.type.limits.min > Long.MAX_VALUE.toULong() / it.type.pageSize }) {
            throw TckAssertionFailure("memory minimum exceeds the harness allocation limit")
        }
        if (module.tables.any { it.type.limits.min > specLimits.maxTableElements.toULong() }) {
            throw TckAssertionFailure("table minimum exceeds the harness allocation limit")
        }
        prepareModule?.invoke(module, store)
        return linker.instantiate(module, store)
    }

    private fun assertMalformedText(bytes: ByteArray) {
        // Quoted WAT must exercise the text parser. Passing it to the binary
        // decoder would also reject well-formed text for its missing magic.
        val text = bytes.decodeToString()
        if (!text.encodeToByteArray().contentEquals(bytes)) return
        try {
            WatComposer.compose(text)
        } catch (_: WatException) {
            return
        }
        throw TckAssertionFailure("expected malformed text, but WAT composition succeeded")
    }

    private suspend fun ScriptModules.executeAction(action: WastAction, workers: ScriptThreads?): List<Value> {
        val instance = resolveActionInstance(action.module)
        return when (action) {
            is WastAction.Invoke -> {
                val export = instance.export(action.field)
                    ?: throw LinkException("unknown export '${action.field}'")
                val function = export.desc as? ExportDesc.Function
                    ?: throw LinkException("export '${action.field}' is not a function")
                val type = instance.module.functionType(function.index)
                val arguments = action.arguments.mapIndexed { index, value ->
                    value.toRuntimeValue(type.params.getOrNull(index), instance.module)
                }
                if (workers == null) instance.invoke(action.field, arguments)
                else workers.invoke(instance, function.index, arguments, worker)
            }
            is WastAction.Get -> {
                val export = instance.export(action.field)
                    ?: throw LinkException("unknown export '${action.field}'")
                val global = export.desc as? ExportDesc.Global
                    ?: throw LinkException("export '${action.field}' is not a global")
                listOf(instance.globals[global.index].value)
            }
        }
    }

    private fun assertValues(expected: List<WastValue>, actual: List<Value>) {
        if (expected.size != actual.size) {
            throw TckAssertionFailure("expected ${expected.size} result(s), got ${actual.size}: $actual")
        }
        expected.zip(actual).forEachIndexed { index, (expectedValue, actualValue) ->
            if (!expectedValue.matches(actualValue)) {
                throw TckAssertionFailure("result $index: expected $expectedValue, got $actualValue")
            }
        }
    }

    private suspend inline fun <reified T : Throwable> expectFailure(
        expectedText: String,
        action: suspend () -> Unit,
    ) {
        val failure = captureFailure(action)
        if (failure !is T) {
            throw TckAssertionFailure("expected ${T::class.simpleName}, got ${failure.describe()}")
        }
        if (!messageMatches(failure, expectedText)) {
            throw TckAssertionFailure("expected '$expectedText', got '${failure.message}'")
        }
    }

    private suspend inline fun captureFailure(action: suspend () -> Unit): Throwable {
        return try {
            action()
            throw TckAssertionFailure("expected command to fail, but it succeeded")
        } catch (failure: TckAssertionFailure) {
            throw failure
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            failure
        }
    }
}

internal fun WastCommand.AssertReturn.matchesAlternative(actual: List<Value>): Boolean =
    actual.size == 1 && either.any { it.matches(actual.single()) }

private fun WastCommand.commandName(): String = when (this) {
    is WastCommand.Thread -> "thread"
    is WastCommand.Wait -> "wait"
    is WastCommand.Module -> "module"
    is WastCommand.ModuleDefinition -> "module_definition"
    is WastCommand.ModuleInstance -> "module_instance"
    is WastCommand.Register -> "register"
    is WastCommand.Action -> "action"
    is WastCommand.AssertReturn -> "assert_return"
    is WastCommand.AssertTrap -> "assert_trap"
    is WastCommand.AssertExhaustion -> "assert_exhaustion"
    is WastCommand.AssertSuspension -> "assert_suspension"
    is WastCommand.AssertException -> "assert_exception"
    is WastCommand.AssertMalformed -> "assert_malformed"
    is WastCommand.AssertInvalid -> "assert_invalid"
    is WastCommand.AssertUnlinkable -> "assert_unlinkable"
    is WastCommand.AssertUninstantiable -> "assert_uninstantiable"
}

internal fun WastValue.toRuntimeValue(
    expectedType: ValType? = null,
    typeContext: Module? = null,
): Value = when (type.lowercase()) {
    "i32" -> Value.I32(parseIntegerBits(requireValue(), 32).toInt())
    "i64" -> Value.I64(parseIntegerBits(requireValue(), 64).toLong())
    "f32" -> Value.F32(Float.fromBits(float32Bits(requireValue())))
    "f64" -> Value.F64(Double.fromBits(float64Bits(requireValue())))
    "funcref", "ref.func" -> if (isNull()) Value.NULL_FUNC else
        Value.Ref.Func(parseIntegerBits(requireValue(), 32).toInt())
    "externref", "ref.extern" -> if (isNull()) Value.NULL_EXTERN else
        Value.Ref.Extern(parseIntegerBits(requireValue(), 32).toInt())
    "exnref", "ref.exn" -> {
        requireNullReference()
        Value.NULL_EXN
    }
    "i31ref", "ref.i31" -> if (isNull()) {
        Value.NULL_GC
    } else {
        Value.Ref.I31(parseIntegerBits(requireValue(), 32).toInt())
    }
    "eqref", "structref", "arrayref" -> {
        requireNullReference()
        Value.NULL_GC
    }
    "anyref", "ref.host" -> if (isNull()) {
        Value.NULL_GC
    } else {
        Value.Ref.AnyExtern(
            Value.Ref.Extern(parseIntegerBits(requireValue(), 32).toInt()),
        )
    }
    "nullref", "nullfuncref", "nullexternref", "nullexnref" -> nullReferenceForHeap(type)
    "ref.null" -> nullReferenceForHeap(value, expectedType, typeContext)
    "v128" -> Value.V128(v128Bytes())
    else -> throw TckAssertionFailure("unsupported TCK value type '$type'")
}

internal fun WastValue.matches(actual: Value): Boolean = when (type.lowercase()) {
    "either" -> alternatives.any { it.matches(actual) }
    "i32" -> actual is Value.I32 && actual.v == parseIntegerBits(requireValue(), 32).toInt()
    "i64" -> actual is Value.I64 && actual.v == parseIntegerBits(requireValue(), 64).toLong()
    "f32" -> actual is Value.F32 && float32Matches(requireValue(), actual.v.toRawBits())
    "f64" -> actual is Value.F64 && float64Matches(requireValue(), actual.v.toRawBits())
    // WABT encodes (ref.func) as 0 and wasm-tools omits the value.
    // Both denote a non-null function, independent of its numeric index.
    "funcref", "ref.func" -> actual is Value.Ref.Func &&
        if (value == "null") actual.isNullRef() else !actual.isNullRef()
    "externref", "ref.extern" -> when (value) {
        null -> (actual is Value.Ref.Extern || actual is Value.Ref.Host) && !actual.isNullRef()
        "null" -> actual == Value.NULL_EXTERN || actual is Value.Ref.Host && actual.value == null
        else -> actual is Value.Ref.Extern && actual.handle == parseIntegerBits(value, 32).toInt()
    }
    "exnref", "ref.exn" -> actual is Value.Ref.Exn && (actual.value == null) == (value == "null")
    "i31ref", "ref.i31" -> when (value) {
        null -> actual is Value.Ref.I31
        "null" -> actual == Value.NULL_GC
        else -> actual is Value.Ref.I31 && actual.value == parseIntegerBits(value, 32).toInt()
    }
    // wasm-tools omits the value for shape assertions and writes "null" for a null result.
    "eqref", "structref", "arrayref" -> when (value) {
        "null" -> actual == Value.NULL_GC
        null -> when (type.lowercase()) {
            "structref" -> actual is Value.Ref.Gc && actual.value is StructObject
            "arrayref" -> actual is Value.Ref.Gc && actual.value is ArrayObject
            else -> actual is Value.Ref.I31 || actual is Value.Ref.Gc && actual.value != null
        }
        else -> false
    }
    "anyref", "ref.host" -> when (value) {
        "null" -> actual == Value.NULL_GC
        null -> actual is Value.Ref.I31 || actual is Value.Ref.AnyExtern ||
            actual is Value.Ref.Gc && actual.value != null
        else -> actual is Value.Ref.AnyExtern &&
            actual.external == Value.Ref.Extern(parseIntegerBits(value, 32).toInt())
    }
    "refnull" -> isNull() && actual is Value.Ref && actual.isNullReference()
    "nullref", "nullfuncref", "nullexternref", "nullexnref" ->
        isNull() && actual is Value.Ref && actual.isNullReference() && nullReferenceKindMatches(type, actual)
    "ref.null" ->
        actual is Value.Ref &&
            actual.isNullReference() &&
            nullReferenceKindMatches(value, actual)
    "v128" -> actual is Value.V128 && matchesVector(actual.bytes)
    else -> false
}

private fun WastValue.requireValue(): String = value
    ?: throw TckAssertionFailure("TCK value '$type' has no value")

private fun WastValue.isNull(): Boolean = value == null || value == "null"

private fun WastValue.requireNullReference() {
    if (!isNull()) {
        throw TckAssertionFailure(
            "TCK value '$type' cannot be materialized from non-null identity '${value}'",
        )
    }
}

private fun Value.Ref.isNullReference(): Boolean = isNullRef()

private fun nullReferenceForHeap(
    heapName: String?,
    expectedType: ValType? = null,
    typeContext: Module? = null,
): Value.Ref = when (heapName?.lowercase()) {
    "extern", "externref", "noextern", "nullexternref" -> Value.NULL_EXTERN
    "exn", "exnref", "noexn", "nullexnref" -> Value.NULL_EXN
    "func", "funcref", "nofunc", "nullfuncref" -> Value.NULL_FUNC
    "any",
    "anyref",
    "eq",
    "eqref",
    "i31",
    "i31ref",
    "struct",
    "structref",
    "array",
    "arrayref",
    "none",
    "nullref",
    -> Value.NULL_GC
    else -> nullReferenceForExpectedType(expectedType, typeContext)
}

private fun nullReferenceKindMatches(heapName: String?, actual: Value.Ref): Boolean =
    when (nullReferenceForHeap(heapName)) {
        is Value.Ref.Extern -> actual is Value.Ref.Extern || actual is Value.Ref.Host
        is Value.Ref.Exn -> actual is Value.Ref.Exn
        is Value.Ref.Cont -> actual is Value.Ref.Cont
        is Value.Ref.Func -> actual is Value.Ref.Func
        is Value.Ref.Gc -> actual is Value.Ref.Gc
        else -> false
    }

private fun nullReferenceForExpectedType(
    type: ValType?,
    module: Module?,
): Value.Ref {
    val heap = (type as? RefType)?.heap ?: return Value.NULL_GC
    return when (heap) {
        HeapType.Extern, HeapType.NoExtern -> Value.NULL_EXTERN
        HeapType.Exn, HeapType.NoExn -> Value.NULL_EXN
        HeapType.Func, HeapType.NoFunc -> Value.NULL_FUNC
        is HeapType.Index ->
            if (module?.types?.getOrNull(heap.value) is FuncType) {
                Value.NULL_FUNC
            } else {
                Value.NULL_GC
            }
        else -> Value.NULL_GC
    }
}

private fun parseIntegerBits(source: String, width: Int): ULong {
    val text = source.replace("_", "")
    if (text.startsWith("-")) {
        val signed = if (text.startsWith("-0x")) {
            -text.substring(3).toULong(16).toLong()
        } else {
            text.toLong()
        }
        return if (width == 32) signed.toUInt().toULong() else signed.toULong()
    }
    val unsigned = if (text.startsWith("0x")) text.substring(2).toULong(16) else text.toULong()
    if (width == 32 && unsigned > UInt.MAX_VALUE.toULong()) {
        throw TckAssertionFailure("i32 bit pattern is out of range: $source")
    }
    return unsigned
}

private fun float32Bits(source: String): Int = when (source) {
    "nan:canonical", "nan:arithmetic" -> 0x7FC00000
    else -> parseIntegerBits(source, 32).toInt()
}

private fun float64Bits(source: String): Long = when (source) {
    "nan:canonical", "nan:arithmetic" -> 0x7FF8000000000000L
    else -> parseIntegerBits(source, 64).toLong()
}

private fun float32Matches(expected: String, bits: Int): Boolean = when (expected) {
    "nan:canonical" -> bits and 0x7FFFFFFF == 0x7FC00000
    "nan:arithmetic" -> bits and 0x7FC00000 == 0x7FC00000
    else -> bits == float32Bits(expected)
}

private fun float64Matches(expected: String, bits: Long): Boolean = when (expected) {
    "nan:canonical" -> bits and 0x7FFFFFFFFFFFFFFFL == 0x7FF8000000000000L
    "nan:arithmetic" -> bits and 0x7FF8000000000000L == 0x7FF8000000000000L
    else -> bits == float64Bits(expected)
}

private fun WastValue.laneWidth(): Int {
    val lane = laneType ?: throw TckAssertionFailure("v128 constant has no lane_type")
    val width = when (lane) {
        "i8" -> 1
        "i16" -> 2
        "i32", "f32" -> 4
        "i64", "f64" -> 8
        else -> throw TckAssertionFailure("unsupported v128 lane type '$lane'")
    }
    if (lanes.size * width != 16) {
        throw TckAssertionFailure("v128 $lane needs ${16 / width} lanes, got ${lanes.size}")
    }
    return width
}

private fun WastValue.matchesVector(bytes: ByteArray): Boolean {
    if (bytes.size != 16) return false
    val width = laneWidth()
    for (i in lanes.indices) {
        var bits = 0L
        repeat(width) { j -> bits = bits or ((bytes[i * width + j].toLong() and 255) shl (8 * j)) }
        val matches = when (laneType) {
            "f32" -> float32Matches(lanes[i], bits.toInt())
            "f64" -> float64Matches(lanes[i], bits)
            else -> bits == (parseIntegerBits(lanes[i], width * 8).toLong() and (-1L ushr (64 - width * 8)))
        }
        if (!matches) return false
    }
    return true
}

private fun WastValue.v128Bytes(): ByteArray {
    val width = laneWidth()
    val result = ByteArray(16)
    lanes.forEachIndexed { laneIndex, laneValue ->
        val bits = when (laneType) {
            "f32" -> float32Bits(laneValue).toULong()
            "f64" -> float64Bits(laneValue).toULong()
            else -> parseIntegerBits(laneValue, width * 8)
        }
        repeat(width) { byteIndex ->
            result[laneIndex * width + byteIndex] = (bits shr (byteIndex * 8)).toByte()
        }
    }
    return result
}

private fun messageMatches(failure: Throwable, expected: String): Boolean {
    if (failure is WasmTrap && expected == failure.kind.specMessage) return true
    val text = expected.normalizeDiagnostic()
    if (text.isEmpty()) return false
    if (failure !is WasmTrap) return failure.message?.normalizeDiagnostic() == text
    val kind = failure.kind
    if (text == kind.specMessage) return true
    // Upstream also uses a few shortened diagnostics. Restrict each to the
    // corresponding traps, so guest names and error details cannot satisfy a test.
    return when (text) {
        "out of bounds array access" -> kind == TrapKind.ARRAY_OUT_OF_BOUNDS
        "out of bounds" -> kind == TrapKind.OUT_OF_BOUNDS_MEMORY_ACCESS ||
            kind == TrapKind.OUT_OF_BOUNDS_TABLE_ACCESS || kind == TrapKind.ARRAY_OUT_OF_BOUNDS
        "null array reference", "null structure reference", "null i31 reference" ->
            kind == TrapKind.NULL_REFERENCE
        "cast" -> kind == TrapKind.CAST_FAILURE
        "indirect call" -> kind == TrapKind.INDIRECT_CALL_TYPE_MISMATCH
        else -> kind.specMessage == "uninitialized element" &&
            text.substringBeforeLast(' ') == kind.specMessage && text.substringAfterLast(' ').toUIntOrNull() != null
    }
}

private val diagnosticSeparators = Regex("[^a-z0-9]+")

private fun String.normalizeDiagnostic(): String = lowercase()
    .replace(diagnosticSeparators, " ")
    .trim()

private fun Throwable.describe(): String =
    "${this::class.simpleName ?: "Throwable"}${message?.let { ": $it" }.orEmpty()}"
