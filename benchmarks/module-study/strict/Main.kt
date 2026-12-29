import io.heapy.kwasm.generated.KwasmAot

fun main() {
    val guest = KwasmAot()
    check(guest.function1() == 0x01000003)
    check(guest.function0(2L) == 0x01000004L)
    val image = guest.snapshot()
    val next = guest.invoke("advance", Long.MIN_VALUE).single()
    println(KwasmAot.moduleSha256)
    println(next)
    println(guest.function1())
    for (i in image.indices step 8192) println(image.toHexString(i, minOf(i + 8192, image.size)))
}
