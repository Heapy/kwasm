package io.heapy.kwasm

/** Compile-time selector for the JVM-only two-slot expression plan. */
internal expect val USE_TWO_SLOT_I32_EXPRESSION_PLAN: Boolean

/** Fold unsigned shifts and constant masks only on targets that benefit from the extra case. */
internal expect val USE_I32_BIT_EXTRACTION: Boolean
