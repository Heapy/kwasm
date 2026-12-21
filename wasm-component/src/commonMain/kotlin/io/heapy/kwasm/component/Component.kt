package io.heapy.kwasm.component

import io.heapy.kwasm.ExperimentalKwasmApi
import io.heapy.kwasm.binary.InvalidModule
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.binary.ModuleValidationLimits
import io.heapy.kwasm.binary.WasmDecodeException

/** The preamble identifies a layer. Interface versions are resolved independently at link time. */
@ExperimentalKwasmApi
public enum class WasmFormat {
    Core, Component;

    public companion object {
        public fun detect(bytes: ByteArray): WasmFormat {
            if (bytes.size < 8) throw WasmDecodeException("truncated WebAssembly preamble", bytes.size)
            if (bytes[0].toInt() != 0 || bytes[1].toInt() != 0x61 ||
                bytes[2].toInt() != 0x73 || bytes[3].toInt() != 0x6d
            ) throw WasmDecodeException("invalid magic header", 0)
            val word = (bytes[4].toInt() and 255) or ((bytes[5].toInt() and 255) shl 8) or
                ((bytes[6].toInt() and 255) shl 16) or (bytes[7].toInt() shl 24)
            return when (word) {
                1 -> Core
                0x1000d -> Component
                else -> throw WasmDecodeException("unsupported version or layer 0x${word.toUInt().toString(16)}", 4)
            }
        }
    }
}

/** Limits apply to the whole tree, including inline types and nested definitions. */
@ExperimentalKwasmApi
public data class ComponentLimits(
    public val maxBytes: Int = 256 * 1024 * 1024,
    public val maxDepth: Int = 64,
    public val maxDeclarations: Int = 1_000_000,
    public val maxTypeNodes: Int = 100_000,
    public val maxInstances: Int = 4096,
    public val maxStringBytes: Int = 65_536,
    public val maxHandles: Int = 65_536,
    public val maxTasks: Int = 1024,
    public val maxTransferBytes: Int = 64 * 1024 * 1024,
    public val maxElements: Int = 1_000_000,
    public val maxChunkElements: Int = 65_536,
    public val core: ModuleValidationLimits = ModuleValidationLimits(),
    public val coreFeatures: ModuleFeatures = ModuleFeatures(),
) {
    init {
        require(maxBytes > 0 && maxDepth in 1..128 && maxDeclarations > 0)
        require(maxTypeNodes > 0 && maxInstances > 0 && maxStringBytes > 0)
        require(maxHandles in 1 until (1 shl 28) && maxTasks > 0)
        require(maxTransferBytes in 1 until (1 shl 28) && maxElements > 0 && maxChunkElements > 0)
    }
}

/** A validated component can be instantiated repeatedly with independent hosts. */
@ExperimentalKwasmApi
public class Component internal constructor(
    internal val plan: Plan,
    public val limits: ComponentLimits,
    private val source: ByteArray,
) {
    public val imports: Set<String> get() = plan.imports.keys.toSet()
    public val exports: Set<String> get() = plan.exports.keys.toSet()
    public fun importName(key: String): ComponentName? = plan.imports[key]?.name
    public fun exportName(key: String): ComponentName? = plan.exports[key]?.name

    public fun exportSignature(key: String, member: String? = null): String? {
        val shape = plan.exports[key]?.shape ?: return null
        val function = if (member == null) shape else (shape as? Interface)?.fields?.get(member)?.shape
        return (function as? Signature)?.render()
    }

    public fun encodedBytes(): ByteArray = source.copyOf()

    public companion object {
        public fun decode(bytes: ByteArray, limits: ComponentLimits = ComponentLimits()): Component {
            if (bytes.size > limits.maxBytes) throw WasmDecodeException("component exceeds byte limit", 0)
            val source = bytes.copyOf()
            if (WasmFormat.detect(source) != WasmFormat.Component) {
                throw WasmDecodeException("expected a WebAssembly component", 4)
            }
            return Component(decodePlan(source, limits), limits, source)
        }
    }
}

internal fun invalid(message: String): Nothing = throw InvalidModule(message)
internal inline fun valid(condition: Boolean, reason: () -> String) {
    if (!condition) invalid(reason())
}

internal fun linkError(message: String): Nothing = throw ComponentLinkException(message)
internal fun trap(message: String): Nothing = throw ComponentTrap(message)
