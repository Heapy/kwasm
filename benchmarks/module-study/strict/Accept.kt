import io.heapy.kwasm.Store
import io.heapy.kwasm.StoreConfig
import io.heapy.kwasm.Value
import io.heapy.kwasm.binary.Module
import io.heapy.kwasm.fixtures.staticBytes
import io.heapy.kwasm.snapshot.KwasmSnapshot
import java.io.File
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>): Unit = runBlocking {
    val lines = File(args[0]).readLines()
    val guest = Module.decode(staticBytes)
    check(guest.encodedSha256().toHexString() == lines[0])
    val image = lines.drop(3).joinToString("").hexToByteArray()
    val store = Store(StoreConfig(canonicalizeNaNs = true))
    try {
        val instance = KwasmSnapshot.restore(image, guest, store)
        val result = instance.invoke("advance", listOf(Value.I64(Long.MIN_VALUE)))
        check(result == listOf(Value.I64(lines[1].toLong())))
        check(instance.invoke("read") == listOf(Value.I32(lines[2].toInt())))
        File(args[1]).writeBytes(staticBytes)
        println("JVM restored ${image.size} bytes and continued at ${lines[1]}, ${lines[2]}")
    } finally {
        store.cancel()
    }
}
