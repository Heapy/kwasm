package io.heapy.kwasm.benchmarks.study

// Two 4,096-frame stereo streams. Halve the amplitude so addition cannot clip.
internal const val AUDIO_BYTES = 32_768
internal fun sample(position: Int, stream: Int): Int =
    ((position * 1_103_515_245 + 12_345 + 97 * stream).rotateLeft(5 + stream)) shr 1

private const val FILL_WORD = 0x5a5a5a5a

internal fun audioResult(p: Int, operation: String): Int = when (operation) {
    "add" -> sample(p, 0) + sample(p, 1)
    "sub" -> sample(p, 0) - sample(p, 1)
    "mul" -> sample(p, 0) * sample(p, 1)
    "copy" -> sample(p, 0)
    "fill" -> FILL_WORD
    else -> error("unknown audio operation $operation")
}

internal fun audioModule(vector: Boolean, operation: String = "add"): String {
    val type = if (vector) "v128" else "i32"
    val arithmetic = if (vector) "i32x4.$operation" else "i32.$operation"
    val step = if (vector) 16 else 4
    val value = when (operation) {
        "copy" -> "local.get 0 $type.load"
        "fill" -> if (!vector) "i32.const $FILL_WORD" else "v128.const i32x4 $FILL_WORD $FILL_WORD $FILL_WORD $FILL_WORD"
        else -> "local.get 0 $type.load local.get 0 $type.load offset=$AUDIO_BYTES $arithmetic"
    }
    return """
        (module (memory 2)
          (func (export "mix") (result i32) (local i32)
            (loop
              local.get 0 $value $type.store offset=${2 * AUDIO_BYTES}
              local.get 0 i32.const $step i32.add local.tee 0
              i32.const $AUDIO_BYTES i32.lt_u br_if 0)
            i32.const ${3 * AUDIO_BYTES - 4} i32.load))
    """
}
