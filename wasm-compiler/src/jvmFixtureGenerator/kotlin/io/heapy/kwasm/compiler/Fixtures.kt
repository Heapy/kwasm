package io.heapy.kwasm.compiler

import io.heapy.kwasm.ManagedCalls
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import io.heapy.kwasm.wat.WatComposer
import java.io.File

internal fun main(args: Array<String>) {
    val bytes = WatComposer.compose(File(args[0]).readText())
    val module = Module.decode(bytes)
    val stringBytes = WatComposer.compose(File(args[2]).readText())
    val strings = Module.decode(stringBytes)
    val dir = File(args[1])
    val files = mutableMapOf<String, String>()
    for (mode in ManagedCalls.entries) {
        val generator = KotlinGenerator(canonicalizeNaNs = true, references = mode)
        val sites = if (mode == ManagedCalls.Inline) listOf(0, 1, 3, 5, 7, 13, 14, 15, 17, 18, 20, 21, 22, 24)
            .map { CompilationSite(it) } else listOf(CompilationSite(3, listOf(1, 0)))
        val result = KwasmCompiler(strings, generator).compileModule(sites = sites)
        check(result.refusals.isEmpty()) { "reference fixtures ${result.regions}" }
        files += result.kotlinSources("io.heapy.kwasm.fixtures", "Strings$mode")
    }
    val loop = KwasmCompiler(strings, KotlinGenerator(canonicalizeNaNs = true, references = ManagedCalls.Inline))
        .compileModule(sites = listOf(CompilationSite(3, listOf(1, 0))))
    check(loop.refusals.isEmpty())
    files += loop.kotlinSources("io.heapy.kwasm.fixtures", "StringLoop")
    for ((name, passes) in listOf(
        "Optimized" to LoopPasses(),
        "Baseline" to LoopPasses.None,
        "Promoted" to LoopPasses(),
        "Interprocedural" to LoopPasses(),
        "NoInduction" to LoopPasses(induction = false),
        "NoInvariants" to LoopPasses(invariants = false),
        "NoRanges" to LoopPasses(ranges = false),
    )) {
        val modulePasses = if (name == "Interprocedural") ModulePasses() else ModulePasses.None
        val generator = KotlinGenerator(passes, canonicalizeNaNs = true, promoteGlobals = name == "Promoted",
            modulePasses = modulePasses)
        val result = KwasmCompiler(module, generator).compileModule()
        println("$name ${result.emitted.size}/${result.regions.size} ${result.refusals}")
        files += result.kotlinSources("io.heapy.kwasm.fixtures", name)
    }
    for (mode in listOf(ProcedureMode.Inline, ProcedureMode.Shared)) {
        val sites = listOf(4, 7, 9, 13, 16, 18, 19, 21).map { CompilationSite(it) }
        val compiler = KwasmCompiler(module, KotlinGenerator(canonicalizeNaNs = true, procedures = mode))
        val result = compiler.compileModule(sites = sites)
        check(result.refusals.isEmpty()) { result.refusals }
        check(result.emitted.filter { it.procedure == null }.map { it.layout.function } == listOf(16))
        files += result.kotlinSources("io.heapy.kwasm.fixtures", "Procedure$mode")
    }
    val handlerBytes = WatComposer.compose("""
        (module
          (tag)
          (global (export "visits") (mut i32) (i32.const 0))
          (func (param i32)
            local.get 0 if throw 0 end)
          (func (export "drive") (param i32) (result i32)
            block
              try_table (catch 0 0)
                loop
                  global.get 0 i32.const 1 i32.add global.set 0
                  local.get 0 i32.const 1 i32.sub local.tee 0 i32.eqz call 0
                  br 0
                end
              end
              i32.const -1 return
            end
            global.get 0))
    """.trimIndent())
    val handler = KwasmCompiler(Module.decode(handlerBytes),
        KotlinGenerator(canonicalizeNaNs = true, procedures = ProcedureMode.Shared))
        .compileModule(sites = listOf(CompilationSite(1, listOf(0, 0, 0))))
    check(handler.emitted.single().procedure != null)
    files += handler.kotlinSources("io.heapy.kwasm.fixtures", "Handler")
    val regionBytes = WatComposer.compose("""
        (module
          (memory 1 2)
          (global (mut i32) (i32.const 0))
          (func (export "mix") (param i32) (result i32) (local i32)
            local.get 0 local.set 1
            (loop
              global.get 0 local.get 1 i32.add global.set 0
              local.get 1 i32.const 1 i32.sub local.tee 1 br_if 0)
            i32.const 1 memory.grow drop
            (loop
              global.get 0 i32.const 2 i32.mul global.set 0
              local.get 1 i32.const 1 i32.add local.tee 1 local.get 0 i32.lt_u br_if 0)
            global.get 0))
    """.trimIndent())
    val regions = KwasmCompiler(Module.decode(regionBytes), KotlinGenerator(
        canonicalizeNaNs = true, promoteGlobals = true, modulePasses = ModulePasses(loopsOnly = true),
    )).compileModule(sites = listOf(CompilationSite(0, listOf(2)), CompilationSite(0, listOf(6))))
    check(regions.emitted.size == 2) { regions.refusals }
    files += regions.kotlinSources("io.heapy.kwasm.fixtures", "Regions")
    val integerBytes = WatComposer.compose(integerGuest())
    val numeric = KwasmCompiler(Module.decode(integerBytes), KotlinGenerator(canonicalizeNaNs = true)).compileModule()
    check(numeric.refusals.isEmpty()) { "missing integer operations: ${numeric.refusals}" }
    files += numeric.kotlinSources("io.heapy.kwasm.fixtures", "Integers")
    val aliasBytes = WatComposer.compose("""
        (module
          (import "env" "a" (global (mut i32))) (import "env" "b" (global (mut i32)))
          (func (export "test") (param i32) (result i32)
            (loop
              global.get 0 i32.const 1 i32.add global.set 0
              global.get 1 i32.const 2 i32.mul global.set 1
              local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
            global.get 1))
    """.trimIndent())
    files += KwasmCompiler(Module.decode(aliasBytes), KotlinGenerator(canonicalizeNaNs = true, promoteGlobals = true))
        .compileModule().kotlinSources("io.heapy.kwasm.fixtures", "Aliases")
    val bindingBytes = WatComposer.compose("""
        (module
          (import "env" "setting" (func (result i32)))
          (func (export "test") (param i32) (result i32) (local i32)
            (loop
              local.get 1 call 0 i32.add local.set 1
              local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0)
            local.get 1))
    """.trimIndent())
    files += KwasmCompiler(Module.decode(bindingBytes), KotlinGenerator(canonicalizeNaNs = true, modulePasses = ModulePasses()))
        .compileModule().kotlinSources("io.heapy.kwasm.fixtures", "Bindings")
    val growingBytes = WatComposer.compose("""
        (module (memory 7 11 (pagesize 1))
          (func (export "exchange") (param i32 i32) (result i32)
            local.get 0 local.get 1 i32.store
            local.get 0 i32.load))
    """.trimIndent())
    val growing = Module.decode(growingBytes, features = ModuleFeatures(customPageSizes = true))
    files += KwasmCompiler(growing, KotlinGenerator(canonicalizeNaNs = true))
        .compileModule().kotlinSources("io.heapy.kwasm.fixtures", "Growing")
    val staticBytes = WatComposer.compose("""
        (module
          (memory 1)
          (data (i32.const 5) "\03\00\00\01")
          (global (mut i64) (i64.const -1))
          (global i32 (i32.const 5))
          (func (export "advance") (param i64) (result i64)
            global.get 0 global.get 1 i32.load i64.extend_i32_u i64.add local.get 0 i64.add global.set 0
            i32.const 1 global.get 0 i64.store16 offset=4
            global.get 0)
          (func (export "read") (result i32) i32.const 5 i32.load))
    """.trimIndent())
    val closed = Module.decode(staticBytes).compileStatic()
    check(closed.uncovered.isEmpty()) { closed.uncovered }
    files += closed.sources
    val byteMemory = WatComposer.compose("""
        (module (memory 9 (pagesize 1))
          (data (i32.const 8) "\7f")
          (func (export "exchange") (param i64) (result i32)
            i32.const 8 i32.load8_u
            i32.const 0 local.get 0 i64.store offset=1))
    """.trimIndent())
    val tiny = Module.decode(byteMemory, features = ModuleFeatures(customPageSizes = true)).compileStatic()
    check(tiny.uncovered.isEmpty()) { tiny.uncovered }
    files["ByteMemory.kt"] = tiny.sources.getValue("KwasmAot.kt")
        .replaceFirst("package io.heapy.kwasm.generated", "package io.heapy.kwasm.fixtures.tiny")
    files["Guest.kt"] = """
        package io.heapy.kwasm.fixtures
        internal val bindingBytes: ByteArray get() = "${bindingBytes.toHexString()}".hexToByteArray()
        internal val growingBytes: ByteArray get() = "${growingBytes.toHexString()}".hexToByteArray()
        internal val byteMemory: ByteArray get() = "${byteMemory.toHexString()}".hexToByteArray()
        internal val staticBytes: ByteArray get() = "${staticBytes.toHexString()}".hexToByteArray()
        internal val contractBytes: ByteArray get() = "${bytes.toHexString()}".hexToByteArray()
        internal val stringBytes: ByteArray get() = "${stringBytes.toHexString()}".hexToByteArray()
        internal val handlerBytes: ByteArray get() = "${handlerBytes.toHexString()}".hexToByteArray()
        internal val regionBytes: ByteArray get() = "${regionBytes.toHexString()}".hexToByteArray()
        internal val integerBytes: ByteArray get() = "${integerBytes.toHexString()}".hexToByteArray()
        internal val aliasBytes: ByteArray get() = "${aliasBytes.toHexString()}".hexToByteArray()
    """.trimIndent()
    dir.mkdirs()
    for (old in dir.listFiles().orEmpty()) if (old.name !in files) check(old.delete())
    for ((name, source) in files) dir.resolve(name).writeText(source)
}

private fun integerGuest() = buildString {
    appendLine("(module")
    fun function(name: String, input: String, result: String, binary: Boolean = false) {
        append("(func (export \"$name\") (param $input")
        if (binary) append(" $input")
        append(") (result $result) local.get 0 ")
        if (binary) append("local.get 1 ")
        appendLine("$name)")
    }
    for (type in listOf("i32", "i64")) {
        function("$type.eqz", type, "i32")
        for (op in "eq ne lt_s lt_u gt_s gt_u le_s le_u ge_s ge_u".split(' ')) function("$type.$op", type, "i32", true)
        for (op in "clz ctz popcnt extend8_s extend16_s".split(' ')) function("$type.$op", type, type)
        for (op in "add sub mul div_s div_u rem_s rem_u and or xor shl shr_s shr_u rotl rotr".split(' ')) {
            function("$type.$op", type, type, true)
        }
    }
    function("i64.extend32_s", "i64", "i64")
    function("i64.extend_i32_u", "i32", "i64")
    function("i64.extend_i32_s", "i32", "i64")
    function("i32.wrap_i64", "i64", "i32")
    appendLine(")")
}
