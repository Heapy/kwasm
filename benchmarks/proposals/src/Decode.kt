package io.heapy.kwasm.benchmarks.proposals

import io.heapy.kwasm.benchmarks.PlatformBinary
import io.heapy.kwasm.benchmarks.study.sampleAllocations
import io.heapy.kwasm.binary.ImportDesc
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.binary.ModuleFeatures
import kotlin.time.measureTimedValue
import kotlinx.coroutines.runBlocking

public fun main(args: Array<String>): Unit = runBlocking {
    val bytes = PlatformBinary.read(args[0])
    val enabled = args[1].toBooleanStrict()
    val features = ModuleFeatures(compactImports = enabled)
    val warmups = args[2].toInt()
    val samples = args[3].toInt()
    val mode = args[4]
    fun decode() = Module.decode(bytes, features = features)
    val (first, clock) = measureTimedValue { decode() }
    // Consume every module outside the timed interval. The generated inputs
    // and unchanged guest modules here all have function imports only.
    fun checkModule(module: Module) {
        check(first !== module && first.imports == module.imports && first.functions.size == module.functions.size)
    }
    fun timed(): Long {
        val (module, elapsed) = measureTimedValue { decode() }
        checkModule(module)
        return elapsed.inWholeNanoseconds
    }
    val warm = LongArray(warmups) { timed() }
    val measured = LongArray(samples) {
        when (mode) {
            "time" -> timed()
            "alloc" -> {
                var decoded: Module? = null
                val blank = sampleAllocations {}
                val allocated = sampleAllocations { decoded = decode() }
                checkModule(checkNotNull(decoded))
                if (blank == null || allocated == null) -1 else allocated - blank
            }
            else -> error("unknown probe")
        }
    }
    check(first.encodedBytes().contentEquals(bytes))
    var sum = 0L
    for (import in first.imports) {
        sum = (sum * 31 + import.module.hashCode()) * 31 + import.field.hashCode()
        sum = sum * 31 + (import.desc as ImportDesc.Function).typeIndex
    }
    println("mode=$mode enabled=$enabled size=${bytes.size} imports=${first.imports.size} check=$sum " +
        "first=${clock.inWholeNanoseconds} warm=${warm.joinToString(",")} values=${measured.joinToString(",")}")
}
