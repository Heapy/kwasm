package io.heapy.kwasm.tck

import io.heapy.kwasm.GlobalInstance
import io.heapy.kwasm.Instance
import io.heapy.kwasm.LinkException
import io.heapy.kwasm.Linker
import io.heapy.kwasm.MemoryInstance
import io.heapy.kwasm.Store
import io.heapy.kwasm.TableInstance
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.FuncRefType
import io.heapy.kwasm.binary.FuncType
import io.heapy.kwasm.binary.GlobalType
import io.heapy.kwasm.binary.IndexType
import io.heapy.kwasm.binary.Limits
import io.heapy.kwasm.binary.MemoryType
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.Mutability
import io.heapy.kwasm.binary.TableType
import io.heapy.kwasm.binary.ValType

/** One script owns all registrations and the store backing them. */
internal class ScriptModules(val store: Store, val worker: Boolean = false) {
    val threads = mutableMapOf<String?, ScriptTask>()
    val linker = spectestLinker()
    val definitions = mutableMapOf<String?, Module>()
    private val instances = mutableMapOf<String?, Instance>()

    fun installInstance(name: String?, instance: Instance) {
        instances[null] = instance
        if (name != null) instances[name.removePrefix("$")] = instance
    }

    fun resolveActionInstance(name: String?): Instance =
        instances[name?.removePrefix("$")] ?: throw LinkException(
            if (name == null) "no module has been instantiated" else "unknown module '$name'",
        )

    fun register(alias: String, moduleName: String?) {
        linker.defineInstance(alias, resolveActionInstance(moduleName), replaceNamespace = true)
    }
}

private fun spectestLinker(): Linker = Linker().apply {
    val i32 = GlobalInstance(GlobalType(ValType.I32, Mutability.CONST)).apply { init(Value.I32(666)) }
    val i64 = GlobalInstance(GlobalType(ValType.I64, Mutability.CONST)).apply { init(Value.I64(666L)) }
    val f32 = GlobalInstance(GlobalType(ValType.F32, Mutability.CONST)).apply { init(Value.F32(666.6f)) }
    val f64 = GlobalInstance(GlobalType(ValType.F64, Mutability.CONST)).apply { init(Value.F64(666.6)) }
    val memory = MemoryInstance(MemoryType(Limits(1u, 2u, indexType = IndexType.I32)))
    val table = TableInstance(TableType(FuncRefType, Limits(10u, 20u)))
    val table64 = TableInstance(TableType(FuncRefType, Limits(10u, 20u, indexType = IndexType.I64)))

    fun print(name: String, vararg params: ValType) {
        defineFunction("spectest", name, FuncType(params.toList(), emptyList())) { emptyList() }
    }

    print("print")
    print("print_i32", ValType.I32)
    print("print_i64", ValType.I64)
    print("print_f32", ValType.F32)
    print("print_f64", ValType.F64)
    print("print_i32_f32", ValType.I32, ValType.F32)
    print("print_f64_f64", ValType.F64, ValType.F64)
    defineGlobal("spectest", "global_i32", i32)
    defineGlobal("spectest", "global_i64", i64)
    defineGlobal("spectest", "global_f32", f32)
    defineGlobal("spectest", "global_f64", f64)
    defineMemory("spectest", "memory", memory)
    defineTable("spectest", "table", table)
    defineTable("spectest", "table64", table64)
}
