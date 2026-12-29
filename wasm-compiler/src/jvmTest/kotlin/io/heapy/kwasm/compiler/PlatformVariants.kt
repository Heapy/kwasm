package io.heapy.kwasm.compiler

import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledModule
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.binary.Module

private class TestLoader : ClassLoader(CompiledCode::class.java.classLoader) {
    fun load(region: JvmRegion): CompiledRegion {
        val type = defineClass(region.binaryName, region.bytes, 0, region.bytes.size)
        check(!type.isHidden)
        val code = type.asSubclass(CompiledCode::class.java).getDeclaredConstructor().newInstance()
        return CompiledRegion(region.layout, code)
    }
}

internal actual fun platformVariants(module: Module): List<CompiledModule> {
    val result = KwasmCompiler(module, JvmGenerator(canonicalizeNaNs = true)).compileModule()
    val loader = TestLoader()
    return listOf(
        CompiledModule(result.id, result.emitted.map(loader::load)),
        CompiledModule(result.id, result.emitted.map { it.defineHidden().also { r -> check(r.code.javaClass.isHidden) } }),
    )
}
