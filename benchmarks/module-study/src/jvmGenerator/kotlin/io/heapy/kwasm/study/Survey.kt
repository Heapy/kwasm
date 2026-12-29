package io.heapy.kwasm.study

import io.heapy.kwasm.CompiledPoint
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.*
import java.io.File

private fun List<CompiledPoint>.locations(): String = joinToString(" ") { "${it.body}@${it.pc}" }

private fun Module.survey(name: String, sites: Appendable, frames: Appendable): String {
    val module = this
    val kotlin = KwasmCompiler(module, KotlinGenerator()).compileModule()
    val closed = KotlinGenerator(modulePasses = ModulePasses(loopsOnly = true))
    val bytecode = JvmGenerator()
    val jvm = KwasmCompiler(module, bytecode)
    val classes = jvm.compileModule()
    fun native(backend: NativeBackend) = NativeGenerator(backend, "linuxArm64")
    val generators = listOf(closed, bytecode, native(NativeBackend.C), native(NativeBackend.LLVM), native(NativeBackend.Patch))
    val compilers = generators.map { KwasmCompiler(module, it) }
    val admitted = generators.map { generator ->
        buildSet {
            module.visitLoops(generator) { fn, path -> if (path != null) add(CompilationSite(fn, path)) }
        }
    }
    val accepted = IntArray(compilers.size)
    var loops = 0
    visitLoops { fn, path ->
        loops++
        if (path != null) {
            val eligible = compilers.map { compiler ->
                val result = compiler.compileRegion(fn, path) as? Compilation.Emitted ?: return@map false
                val code = result.output
                if (code is JvmRegion) {
                    val layout = code.layout
                    sites.appendLine(listOf(name, jvm.id.moduleSha256, fn, path.joinToString("."), layout.root,
                        code.bytes.size, layout.entries.locations(), layout.exits.locations()).joinToString(","))
                }
                true
            }
            check(eligible[2] == eligible[3] && (!eligible[4] || eligible[2]))
            for (i in eligible.indices) if (eligible[i]) {
                check(CompilationSite(fn, path) in admitted[i]) { "excluded a compilable loop at $fn/$path" }
                accepted[i]++
            }
        }
    }
    frames.appendLine(listOf(name, jvm.id.moduleSha256, loops, *admitted.map { it.size }.toTypedArray()).joinToString(","))
    fun ModuleCompilation<*>.bytes() = regions.values.sumOf { (it as? Compilation.Emitted<*>)?.bytes?.toLong() ?: 0L }
    return listOf(name, kotlin.id.moduleSha256, functions.size, kotlin.emitted.size, kotlin.bytes(),
        classes.emitted.size, classes.bytes(), loops, *accepted.toTypedArray()).joinToString(",")
}

public fun main(args: Array<String>) {
    val inputs = File(args[0])
    val output = File(args[2])
    output.parentFile.mkdirs()
    output.bufferedWriter().use { out ->
        out.appendLine("guest,sha256,functions,kotlinFunctions,kotlinMethodBytes,jvmFunctions,classBytes," +
            "loops,closedKotlin,jvm,c,llvm,patch")
        File(args[3]).bufferedWriter().use { sites ->
            sites.appendLine("guest,sha256,function,path,body,classBytes,entries,exits")
            File(args[4]).bufferedWriter().use { frames ->
                frames.appendLine("guest,sha256,loops,closedKotlin,jvm,c,llvm,patch")
                for (name in args[1].split(',')) {
                    require(name.matches(Regex("[a-z0-9-]+")))
                    out.appendLine(Module.decode(inputs.resolve("$name.wasm").readBytes()).survey(name, sites, frames))
                }
            }
        }
    }
}
