import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi

@OptIn(NativeRuntimeApi::class, ExperimentalStdlibApi::class)
fun main(args: Array<String>) {
    probe(args) {
        GC.collect()
        GC.lastGCInfo!!.memoryUsageAfter.getValue("heap").totalObjectsSizeBytes
    }
}
