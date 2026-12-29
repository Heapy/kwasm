package io.heapy.kwasm.component

import io.heapy.kwasm.SnapshotFormatException
import io.heapy.kwasm.SnapshotStateException

internal fun invalidState(reason: String): Nothing = throw SnapshotStateException(reason)
internal fun malformedState(reason: String): Nothing = throw SnapshotFormatException(reason)
