package io.heapy.kwasm

/** Compile-time selector for the JVM-only two-slot expression plan. */
internal expect val USE_TWO_SLOT_I32_EXPRESSION_PLAN: Boolean

/** Fold unsigned shifts and constant masks only on targets that benefit from the extra case. */
internal expect val USE_I32_BIT_EXTRACTION: Boolean

/** Isolate non-recursive, read-only plans on the JVM. Native runs better with the shared loop. */
internal expect val USE_SEPARATE_I32_READ_LOOP: Boolean
