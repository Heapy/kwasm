package io.heapy.kwasm

internal actual const val USE_TWO_SLOT_I32_EXPRESSION_PLAN: Boolean = true
internal actual const val USE_I32_BIT_EXTRACTION: Boolean = true

// The read-only dispatcher improves the arm64 JVM. Other JVMs retain
// the shared dispatcher, including when a host blocks property access.
internal actual val USE_SEPARATE_I32_READ_LOOP: Boolean = try {
    preferSeparateReadLoop(System.getProperty("os.arch"))
} catch (_: SecurityException) {
    false
}

internal fun preferSeparateReadLoop(architecture: String?): Boolean =
    architecture.equals("aarch64", ignoreCase = true) ||
        architecture.equals("arm64", ignoreCase = true)
