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

## Register VM and load fusion

At [0507477](https://github.com/Heapy/kwasm/commit/0507477) both builds run
the vector VM on the same SSA with scalar schedule C. Only the second build
combines a full load and its single vector consumer. Use the protocol above
with three order blocks (12 pairs), a 350 ms pilot and the commands below.

| Guest | Warm µs/call, separate → fused | Paired time change %, 95% interval | Peak MiB, separate → fused | Paired RSS change %, 95% interval |
|---|---:|---:|---:|---:|
| JVM scalar | 193.253 → 191.212 | +0.3 [−11.7, +14.0] | 95.156 → 95.367 | +0.6 [−0.9, +2.2] |
| JVM SIMD | 93.501 → 66.476 | −24.8 [−34.1, −14.4] | 96.172 → 95.898 | 0.0 [−0.6, +0.5] |
| Native scalar | 235.308 → 235.540 | −2.8 [−7.9, +2.5] | 19.375 → 19.406 | +0.6 [−0.5, +1.6] |
| Native SIMD | 86.096 → 71.278 | −11.4 [−21.2, −0.3] | 19.398 → 19.422 | +0.1 [+0.0, +0.2] |

Keep the pattern enabled for throughput. Both scalar plans use 112 bytes of
code, 64 of source sites and 12 of scratch. The vector plan goes from 132 to
120 bytes of code, 72 to 64 of source sites and 64 to 48 of scratch. All four
plans enter once and have zero side exits on the first invocation. The Wasm
modules are 85 bytes (scalar) and 90 bytes (SIMD). The scalar plan already has
one scalar superinstruction. The vector plan goes from zero to one.

| Host and mixer | Decode + validate, ms | Link + prepare, ms | First call, ms | Paired first-call change %, 95% interval |
|---|---:|---:|---:|---:|
| JVM scalar | 110.799 → 106.459 | 22.341 → 24.309 | 30.642 → 29.189 | −2.4 [−15.5, +12.6] |
| JVM SIMD | 97.350 → 108.698 | 20.633 → 20.469 | 28.454 → 38.403 | +22.9 [+8.3, +39.4] |
| Native scalar | 0.107 → 0.086 | 0.161 → 0.084 | 0.516 → 0.285 | −14.4 [−42.4, +27.2] |
| Native SIMD | 0.074 → 0.106 | 0.084 → 0.127 | 0.212 → 0.305 | +24.3 [−17.5, +87.2] |

First invocation includes planning. JVM SIMD first-call latency regressed.
The combined JVM SIMD setup change was +7.5% [−1.7, +17.6]. Native startup
was noisy. For one-shot workloads the switch remains available. Comparing
fused-build warm calls within each round, the vector mixer used 65.4% less
time on JVM and 66.7% less on Native. That comparison includes the fourfold
reduction in loop iterations and always runs the scalar case first.

```bash
tools=benchmarks/tools
out=build/fusion
python3 "$tools/register_study.py" build "$out/off" --only-c --no-vector-fusion
python3 "$tools/register_study.py" build "$out/on" --only-c --vector-fusion --guests "$out/off"
python3 "$tools/paired_study.py" "$out/off" "$out/on" "$out/results" \
  --cases audio audio-simd --blocks 3 --ms 350
```
