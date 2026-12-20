package io.heapy.kwasm

internal actual fun registerSelection(): String? = System.getenv("KWASM_REGISTER_SELECTION")
