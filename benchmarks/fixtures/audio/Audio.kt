package io.heapy.kwasm.benchmarks.study

// Two 4,096-frame stereo streams. Halve the amplitude so addition cannot clip.
internal const val AUDIO_BYTES = 32_768
internal fun sample(position: Int, stream: Int): Int =
    ((position * 1_103_515_245 + 12_345 + 97 * stream).rotateLeft(5 + stream)) shr 1

internal fun audioModule(vector: Boolean): String {
    val type = if (vector) "v128" else "i32"
    val add = if (vector) "i32x4.add" else "i32.add"
    val step = if (vector) 16 else 4
    return """
        (module (memory 2)
          (func (export "mix") (result i32) (local i32)
            (loop
              local.get 0
              local.get 0 $type.load
              local.get 0 $type.load offset=$AUDIO_BYTES
              $add
              $type.store offset=${2 * AUDIO_BYTES}
              local.get 0 i32.const $step i32.add local.tee 0
              i32.const $AUDIO_BYTES i32.lt_u br_if 0)
            i32.const ${3 * AUDIO_BYTES - 4} i32.load))
    """
}
