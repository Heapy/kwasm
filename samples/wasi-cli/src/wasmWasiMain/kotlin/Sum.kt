/** A Kotlin/WASI command compiled separately from its Kotlin/Native host. */
fun main() {
    val numbers = commandArguments().map { it.toLong() }
    println("sum = ${numbers.sum()}")
}
