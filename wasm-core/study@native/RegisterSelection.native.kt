@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.heapy.kwasm

import kotlinx.cinterop.toKString
import platform.posix.getenv

internal actual fun registerSelection(): String? = getenv("KWASM_REGISTER_SELECTION")?.toKString()
