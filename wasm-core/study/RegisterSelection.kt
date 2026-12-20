package io.heapy.kwasm

// Only compiled for -Pkwasm.registerVariant=shared. All four schedules share D's dispatch loop.
internal expect fun registerSelection(): String?

private val selection = (registerSelection() ?: "D").also {
    require(it in listOf("A", "B", "C", "D")) { "KWASM_REGISTER_SELECTION must be A, B, C or D" }
}
internal val USE_REGISTER_ACCUMULATOR: Boolean = selection == "B" || selection == "D"
internal val USE_REGISTER_SUPERINSTRUCTIONS: Boolean = selection == "C" || selection == "D"
