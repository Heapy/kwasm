package io.heapy.kwasm

import io.heapy.kwasm.binary.BlockType
import io.heapy.kwasm.binary.Export
import io.heapy.kwasm.binary.ExportDesc
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.Function
import io.heapy.kwasm.binary.Instr
import io.heapy.kwasm.binary.Instr.Call
import io.heapy.kwasm.binary.Instr.I32Const
import io.heapy.kwasm.binary.Instr.If
import io.heapy.kwasm.binary.Instr.LocalGet
import io.heapy.kwasm.binary.Instr.Numeric
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.Memory
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ValType

internal object I32Fixtures {
    val observed = StoreConfig(listener = object : ExecutionListener {})

    fun recursive(trap: Boolean = false): Module = module(
        parameters = 2,
        pages = if (trap) 1u else null,
        body = listOf(
            LocalGet(0), I32Const(0), Numeric(0x4a),
            If(
                BlockType.Single(ValType.I32),
                listOf(
                    LocalGet(1), LocalGet(0), I32Const(1), Numeric(0x6b),
                    LocalGet(1), I32Const(1), Numeric(0x6a), Call(0), Numeric(0x6a),
                ),
                if (trap) listOf(LocalGet(1), Instr.Load(0x28, 0, 0u)) else listOf(LocalGet(1)),
            ),
        ),
    )

    fun module(parameters: Int = 0, locals: Int = 0, pages: ULong? = null, body: List<Instr>): Module =
        validatedModule {
            types += FuncType(List(parameters) { ValType.I32 }, listOf(ValType.I32))
            if (pages != null) memories += Memory(MemoryType(Limits(pages, 2u)))
            functions += Function(0, List(locals) { ValType.I32 }, body)
            exports += Export("run", ExportDesc.Function(0))
        }

    fun instance(module: Module, config: StoreConfig = StoreConfig()): Instance =
        Instance(Store(config), module, ResolvedImports())

    suspend fun Instance.invokeI32(vararg arguments: Int): List<Value> =
        invoke("run", arguments.map { Value.I32(it) })
}
