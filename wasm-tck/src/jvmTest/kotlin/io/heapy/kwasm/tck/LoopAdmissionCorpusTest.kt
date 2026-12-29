package io.heapy.kwasm.tck

import io.heapy.kwasm.CompiledCode
import io.heapy.kwasm.CompiledRegion
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.compiler.CodeGenerator
import io.heapy.kwasm.compiler.Compilation
import io.heapy.kwasm.compiler.CompilationSite
import io.heapy.kwasm.compiler.GeneratedCode
import io.heapy.kwasm.compiler.JvmGenerator
import io.heapy.kwasm.compiler.KotlinGenerator
import io.heapy.kwasm.compiler.KwasmCompiler
import io.heapy.kwasm.compiler.ManagedRegisterGenerator
import io.heapy.kwasm.compiler.NativeBackend
import io.heapy.kwasm.compiler.NativeGenerator
import io.heapy.kwasm.compiler.SharedCodeCache
import io.heapy.kwasm.compiler.installJitLoop
import io.heapy.kwasm.compiler.visitLoops
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking

class LoopAdmissionCorpusTest {
    @Test
    fun hotLoopsExecuteTheSameCommands(): Unit = runBlocking {
        val cache = SharedCodeCache(4 * 1024 * 1024, timeout = 5.seconds)
        val checked = mutableSetOf<String>()
        var declined = 0
        var armed = 0
        var loaded = 0
        var entries = 0L
        try {
            val ran = runCompiledCorpus("JVM JIT") { module, store ->
                val jvm = JvmGenerator(store.config.canonicalizeNaNs)
                val sites = module.sites(jvm)
                if (checked.add(KwasmCompiler(module, jvm).id.moduleSha256)) {
                    val all = module.sites(null)
                    if (all.isNotEmpty()) {
                        val generators = listOf(
                            jvm, KotlinGenerator(), ManagedRegisterGenerator(),
                            NativeGenerator(NativeBackend.C, "linuxArm64"),
                            NativeGenerator(NativeBackend.LLVM, "linuxArm64"),
                            NativeGenerator(NativeBackend.Patch, "linuxArm64"),
                        )
                        for (generator in generators) {
                            val accepted = if (generator === jvm) sites else module.sites(generator)
                            val compiler = KwasmCompiler(module, generator)
                            for (site in all - accepted) {
                                check(compiler.compileRegion(site.function, site.path) is Compilation.Declined) {
                                    "missed compilable loop ${compiler.id} at $site"
                                }
                                declined++
                            }
                        }
                    }
                }
                for (site in sites) {
                    val installed = store.installJitLoop(module, site.function, site.path, 1, cache, jvm) { code, _ ->
                        val region = code.defineHidden()
                        loaded++
                        val counted = CompiledRegion(region.layout) { frame, block ->
                            val exit = region.code.run(frame, block)
                            if (exit != CompiledCode.UNAVAILABLE) entries++
                            exit
                        }
                        GeneratedCode(counted, code.bytes.size)
                    }
                    if (installed) armed++
                }
            }
            if (ran) println("kwasm JVM JIT armed $armed loops, loaded $loaded classes, $entries entries, $declined refusals checked")
        } finally {
            cache.clear()
        }
    }

    private fun Module.sites(generator: CodeGenerator<*>?): Set<CompilationSite> = buildSet {
        visitLoops(generator) { fn, path -> if (path != null) add(CompilationSite(fn, path)) }
    }
}
