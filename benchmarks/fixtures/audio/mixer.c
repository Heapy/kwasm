/* Same buffers as Audio.kt. Leave vectorization and induction to the guest compiler. */
enum { samples = 8192 };

static struct Mixer {
    unsigned left[samples], right[samples], output[samples];
} streams;

struct Mixer *buffer(void) {
    return &streams;
}

unsigned mix(void) {
    for (unsigned i = 0; i < samples; ++i)
        streams.output[i] = streams.left[i] + streams.right[i];
    return streams.output[samples - 1];
}
