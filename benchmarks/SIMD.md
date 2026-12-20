# Portable SIMD measurements

## Stack storage

Use a lazy second `LongArray` for the upper 64 bits. Each vector occupies one
stack slot. Only stacks that have carried a vector pay eight more bytes per
slot of capacity. Each scalar-only stack adds one nullable pointer. Host
values and snapshot records still carry 16 little-endian bytes.

Compared [object storage](https://github.com/Heapy/kwasm/commit/8c6444c)
with [primitive words](https://github.com/Heapy/kwasm/commit/d0c081f).
The audio guest mixes two 4,096-frame stereo streams at half amplitude.
The driver checks all 8,192 output samples before and after the timing loop.
Both builds use register variant C for scalar audio. The SIMD guest runs
entirely in the interpreter in these two revisions. Its result, input bytes
and instruction selection are identical across builds.

| Guest | Warm µs/call, object → words | Paired time change %, 95% interval | Peak MiB, object → words | Paired RSS change %, 95% interval |
|---|---:|---:|---:|---:|
| jvm/audio | 143.237 → 134.956 | -6.5 [-19.0, +7.8] | 95.469 → 94.984 | -0.1 [-0.9, +0.8] |
| jvm/audio-simd | 429.222 → 275.066 | -31.1 [-40.9, -19.8] | 206.094 → 95.531 | -54.0 [-61.2, -45.6] |
| jvm/coremark | 126357.169 → 154080.211 | +3.4 [-10.6, +19.6] | 129.891 → 128.750 | -1.7 [-6.4, +3.1] |
| jvm/kotlin | 68288.018 → 63844.000 | -0.5 [-26.9, +35.4] | 164.938 → 165.453 | -6.8 [-16.6, +4.2] |
| native/audio | 155.179 → 189.434 | +12.5 [-0.9, +27.8] | 19.344 → 19.266 | +0.2 [-1.5, +2.1] |
| native/audio-simd | 1096.337 → 550.202 | -49.8 [-55.2, -43.9] | 19.000 → 12.367 | -35.3 [-36.4, -34.1] |
| native/coremark | 231693.721 → 256234.323 | +7.9 [-5.0, +22.5] | 19.336 → 19.242 | +0.6 [-1.2, +2.4] |
| native/kotlin | 144155.067 → 146845.458 | -2.0 [-13.8, +11.4] | 112.438 → 113.961 | +2.4 [-2.1, +7.0] |

Warm time and process high-water RSS decreased on SIMD audio on both hosts.
Scalar intervals include zero and leave room for regressions. For example,
the upper bound on Native scalar audio is +27.8%. Scalar audio still finished
sooner than SIMD audio on the primitive interpreter. These data only decide
the stack representation.

### Measurement protocol

Apple M4 Max, macOS 27.2.1, Corretto 17.0.21.1, Kotlin 2.5.0, Kotlin/Native
release, validated stack checks off. The release executable grew 336 bytes
and the compressed JVM core jar grew 621 bytes. For each host and workload
eight pairs followed object-first, words-first, words-first, object-first
twice. Separate fresh processes measured one cold invocation and a warm loop
with three warmups and five measured intervals. JVM options were
`-Xms64m -Xmx512m -Xbatch`. A 300 ms pilot on the object build set a fixed
call count shared by both builds. A unit-cost source interpreter checked the
guest results on both targets. No processes were dropped. One-minute load
averages at warm process launch ranged from 9.4 to 44.0.

Columns with arrows show process medians. Changes use the geometric mean
of within-pair ratios and a two-sided Student t interval on log ratios across
pairs. RSS includes VM startup, JIT compilation and guest memory. It does
not measure allocations per instruction.

| Guest | Calls per warm interval |
|---|---:|
| jvm/audio | 2397 |
| jvm/audio-simd | 748 |
| jvm/coremark | 3 |
| jvm/kotlin | 6 |
| native/audio | 1968 |
| native/audio-simd | 358 |
| native/coremark | 2 |
| native/kotlin | 3 |

Use the current driver from the two source roots and a fresh output directory.
Use the same compiled guest files on both sides. The runs above reused
the guest artifacts from the [scalar study](REGISTER_STUDY.md).

```bash
tools="$PWD/benchmarks/tools"
out="$PWD/build/paired"
mkdir -p "$out"
(cd "$before" && python3 "$tools/register_study.py" build "$out/object" --only-c)
(cd "$after" && python3 "$tools/register_study.py" build "$out/words" --only-c --guests "$out/object")
python3 "$tools/paired_study.py" "$out/object" "$out/words" "$out/results" \
  --cases audio audio-simd kotlin coremark --blocks 2 --ms 300
```

[The driver](tools/paired_study.py) saves file hashes, workload settings,
cold and warm process logs, measurements in `runs.jsonl`, and `summary.json`.
