package io.heapy.kwasm

import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Import
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Module

/**
 * A runtime external value that can satisfy an import or be registered from an
 * instance export. Function and tag values retain their defining identity.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public sealed class ExternalValue {
    public data class Function(public val binding: FunctionBinding) : ExternalValue()
    public data class Memory(public val memory: MemoryInstance) : ExternalValue()
    public data class Table(public val table: TableInstance) : ExternalValue()
    public data class Global(public val global: GlobalInstance) : ExternalValue()
    public data class Tag(public val tag: TagInstance) : ExternalValue()
}

/** Nominal identity of a WebAssembly exception tag. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class TagInstance(
    public val type: FuncType,
    internal val typeContext: Module? = null,
)

/**
 * Name-based import linker. Definitions are keyed by the exact binary module
 * and field names and are type-checked before any local runtime state is
 * allocated.
 */
@io.heapy.kwasm.ExperimentalKwasmApi
public class Linker {
    private val definitions: MutableMap<String, MutableMap<String, ExternalValue>> = mutableMapOf()

    public fun define(module: String, name: String, value: ExternalValue): Linker = apply {
        val namespace = definitions.getOrPut(module) { mutableMapOf() }
        if (name in namespace) {
            throw LinkException("duplicate linker definition", module, name)
        }
        namespace[name] = value
    }

    public fun defineFunction(
        module: String,
        name: String,
        type: FuncType,
        function: HostFunction,
    ): Linker = define(module, name, ExternalValue.Function(HostImport(type, function)))

    /**
     * Define a function whose pointer arguments address memory owned by the
     * guest instance executing the import.
     */
    public fun defineCallerAwareFunction(
        module: String,
        name: String,
        type: FuncType,
        function: CallerAwareHostFunction,
    ): Linker = define(module, name, ExternalValue.Function(HostImport(type, function)))

    public fun defineMemory(module: String, name: String, memory: MemoryInstance): Linker =
        define(module, name, ExternalValue.Memory(memory))

    public fun defineTable(module: String, name: String, table: TableInstance): Linker =
        define(module, name, ExternalValue.Table(table))

    public fun defineGlobal(module: String, name: String, global: GlobalInstance): Linker =
        define(module, name, ExternalValue.Global(global))

    public fun defineTag(module: String, name: String, tag: TagInstance): Linker =
        define(module, name, ExternalValue.Tag(tag))

    /** Check whether an import name is defined, independently of its kind or signature. */
    public fun isDefined(module: String, name: String): Boolean = definitions[module]?.containsKey(name) == true

    /**
     * Publish exports as one batch. A name conflict rejects the whole batch unless
     * [replaceNamespace] is set, in which case all old names are removed. Already
     * linked instances keep their original bindings.
     */
    public fun defineInstance(
        module: String,
        instance: Instance,
        replaceNamespace: Boolean = false,
    ): Linker = apply {
        val namespace = if (replaceNamespace) null else definitions[module]
        if (namespace != null) {
            instance.module.exports.firstOrNull { it.name in namespace }?.let { conflict ->
                throw LinkException("duplicate linker definition", module, conflict.name)
            }
        }
        val exports = namespace ?: mutableMapOf()
        instance.module.exports.forEach { export ->
            exports[export.name] = instance.externalValue(export.desc)
        }
        definitions[module] = exports
    }

    public fun instantiate(
        module: Module,
        store: Store = Store(),
    ): Instance = Instance.instantiate(store, module, resolve(module, store))

    /** Allocate the private target of a graph restore, without running any initializers. */
    @InternalKwasmApi
    public fun instantiateForComponentRestore(module: Module, store: Store): Instance {
        store.componentGraph = true
        return Instance.forSnapshot(store, module, resolve(module, store))
    }

    private fun resolve(module: Module, store: Store): ResolvedImports {
        val functions = mutableListOf<FunctionBinding>()
        val memories = mutableListOf<MemoryInstance>()
        val tables = mutableListOf<TableInstance>()
        val globals = mutableListOf<GlobalInstance>()
        val tags = mutableListOf<TagInstance>()

        module.imports.forEach { import ->
            val value = definitions[import.module]?.get(import.field)
                ?: throw LinkException("unknown import", import.module, import.field)
            when (import.desc) {
                is ImportDesc.Function -> {
                    val binding = (value as? ExternalValue.Function)?.binding ?: wrongKind(import, "function")
                    functions += if (binding is GuestFunctionAddress && binding.instance.store !== store) {
                        HostImport(binding)
                    } else {
                        binding
                    }
                }
                is ImportDesc.Memory -> memories += (value as? ExternalValue.Memory)?.memory
                    ?: wrongKind(import, "memory")
                is ImportDesc.Table -> tables += (value as? ExternalValue.Table)?.table
                    ?: wrongKind(import, "table")
                is ImportDesc.Global -> globals += (value as? ExternalValue.Global)?.global
                    ?: wrongKind(import, "global")
                is ImportDesc.Tag -> tags += (value as? ExternalValue.Tag)?.tag
                    ?: wrongKind(import, "tag")
            }
        }

        // All binding paths share Instance's validation before allocation or initialization.
        return ResolvedImports(functions, memories, tables, globals, tags)
    }

    private fun wrongKind(import: Import, expected: String): Nothing =
        throw LinkException("import is not a $expected", import.module, import.field)
}

/** A typed callable function export. */
@io.heapy.kwasm.ExperimentalKwasmApi
public class ExportedFunction internal constructor(
    public val type: FuncType,
    internal val instance: Instance,
    private val functionIndex: Int,
) {
    public suspend fun invoke(
        arguments: List<Value> = emptyList(),
    ): List<Value> = instance.invokeFunction(functionIndex, arguments)
}


@InternalKwasmApi
public fun Instance.externalValue(desc: ExportDesc): ExternalValue = when (desc) {
    is ExportDesc.Function -> ExternalValue.Function(functionAddress(desc.index))
    is ExportDesc.Memory -> ExternalValue.Memory(memories[desc.index])
    is ExportDesc.Table -> ExternalValue.Table(tables[desc.index])
    is ExportDesc.Global -> ExternalValue.Global(globals[desc.index])
    is ExportDesc.Tag -> ExternalValue.Tag(tags[desc.index])
}
