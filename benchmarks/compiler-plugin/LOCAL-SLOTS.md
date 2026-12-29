# Initializing locals at a guest call

[Compiler plugin](README.md#replay) · [Slot initialization](../../wasm-core/src/wasm/core/RuntimeValueStack.kt) · [Correctness tests](../../wasm-core/test/wasm/core/LocalInitializationTest.kt)

The compiler's Core graph isolated a cost shared by both JVM generators.
Each [original process](results/core-allocation-processes.csv) warmed the
guest 12 times on JVM or three on Native and then took five measurements
with an adjacent empty probe. Four independent processes per policy
retained all 220 samples. All calls returned the same labels and left
22,472 guest bytes live. On JVM the two generated paths each allocated
2,234,256 extra bytes per invocation relative to the register VM.
`indexed`, `access` and `terminal` had the same counts as the VM.

JFR identified 24-byte `AbstractList.IteratorImpl` objects created by
`RuntimeValueStack.appendZeroLocals` while setting up a real guest frame.
This includes calls outside the generated regions. Iterating over the
frozen local declarations by index removes the iterator, including when
a declaration contains references or vectors and cannot use a numeric
template. Resolving nulls still uses the active module. The
[follow-up](results/slot-allocation-processes.csv) changed that loop
alone and used two fresh processes per host and policy.

| Host and mode | Iterator | Indexed traversal | Unit per invocation |
|---|---:|---:|---|
| JVM register VM | 582,896 | 582,896 | bytes |
| JVM Kotlin AOT or bytecode | 2,817,152 | 582,896 | bytes |
| Native register VM | 109,148 | 16,059 | managed objects |
| Native Kotlin AOT | 109,153 | 16,059 | managed objects |

The JVM saving with compiled code equals 93,094 objects of 24 bytes each,
exactly the Native Kotlin AOT difference. The JFR recordings sampled 1,855
refills on this stack with Kotlin AOT before the change and zero afterwards.
The original JVM register VM had only nine such samples, with no difference
in the post-warmup allocation probes. Native removed 85.3% of the objects
even in the VM. [Twelve additional processes](results/slot-access-allocation-processes.csv)
confirmed the VM counts for `indexed`, `access` and `terminal` with
indexed traversal on both hosts. [All 60 probes](results/slot-access-allocations.csv)
retained the same 22,472 guest bytes.

[Separate metered invocations](results/core-slots-coverage.csv) charged
6,988,598 units on every host and variant. Both sets of generated regions
covered 551,984 units in 61,326 committed entries with zero exits. This
includes the first call. The warmed source trace starts after initialization.

## Time and instructions

[Four pairs per policy](results/core-slots.csv) compare each `slots-*`
arm with its own iterator control. Warm time is the cost of the whole graph
analysis. The other columns include startup, warm-up, all analyses and
teardown. Values are paired changes in percent with 95% intervals.

| Host and mode | Warm time | Process time | Process instructions |
|---|---:|---:|---:|
| JVM VM | −3.5 [−41.3, +58.7] | −1.7 [−39.4, +59.3] | −0.9 [−1.3, −0.4] |
| JVM Kotlin AOT | −6.7 [−31.9, +27.7] | −0.9 [−31.9, +44.2] | −1.1 [−1.2, −0.9] |
| JVM class | +2.9 [−31.4, +54.5] | −13.6 [−37.6, +19.5] | −1.4 [−1.7, −1.1] |
| Native VM | +6.6 [−12.3, +29.4] | +5.2 [−16.7, +32.8] | −1.7 [−2.2, −1.2] |
| Native Kotlin AOT | +2.0 [−31.4, +51.7] | −0.3 [−24.9, +32.3] | −1.7 [−2.2, −1.2] |

[Process records](results/core-slots-processes.csv) include the original
VM and all 48 launches. Six JVM and five Native processes exceeded both
[delay thresholds](../module-study/README.md#shared-hosts). The load
ceiling was 26, with recorded ranges of 10.74–25.99 and 18.55–25.71.
All timings are retained. No elapsed time or RSS interval excludes zero.

Keep indexed traversal in the common initializer for its allocation
savings, with one implementation for all tiers. Every comparison also
retired fewer instructions. These runs give no evidence for a claim of
faster compilation or for switching execution tiers.

## Reproduction

Use the [replay build](README.md#replay) with execution counters disabled
in two independent trees. The controls differ by [this patch](iterator.patch)
which restores traversal by iterator. Point `build` at that build and
`slots` at the one with indexed traversal. Both use the same WAT training
trace and Core input, JDK 17 and a release Native host.

```bash
input="$out/replay/core"
for host in jvm native
do
  policies=(vm fixed-aot)
  if [[ "$host" == jvm ]]; then policies+=(fixed-class); fi
  variants=()
  checks=()
  for p in "${policies[@]}"
  do
    variants+=(--variant "slots-$p" "$p" "$slots")
    checks+=("slots-$p")
  done
  python3 "$opt/allocations.py" "$input" "$out/slot-alloc-$host" --hosts "$host" \
    --build "$slots" --cases plugin --policies "${policies[@]}" --rounds 2
  python3 "$opt/allocations.py" "$input" "$out/slot-extra-$host" --hosts "$host" \
    --build "$slots" --cases plugin --policies indexed access terminal --rounds 2
  python3 "$opt/compare.py" "$input" "$before/control" "$out/slot-time-$host" \
    --hosts "$host" --build "$build" --cases plugin --rounds 4 --no-chasm \
    --policies "${policies[@]}" "${variants[@]}" --contrast "${policies[@]}" \
    --separate-coverage "${policies[@]}" "${checks[@]}"
done
```

For the original allocation series use `--build "$build" --rounds 4`
and add `indexed access terminal` after `vm`. The two additional
traces below sample allocations on JVM outside all timing runs.
Their refill events identify stacks. Use the thread allocation
counter for bytes per call.

```bash
export KWASM_PLUGIN_MODULE="$input/plugin.wasm" KWASM_PLUGIN_GRAPH="$input/graph.bin"
export KWASM_PLUGIN_LABELS="$input/labels.bin"
jfr configure --input none +jdk.ObjectAllocationInNewTLAB#enabled=true \
  +jdk.ObjectAllocationInNewTLAB#stackTrace=true +jdk.ObjectAllocationOutsideTLAB#enabled=true \
  +jdk.ObjectAllocationOutsideTLAB#stackTrace=true --output "$out/alloc.jfc"
for version in iterator slots
do
  stage="$build/stage"
  if [[ "$version" == slots ]]; then stage="$slots/stage"; fi
  java -Xms64m -Xmx1g -Xbatch -XX:TLABSize=32768 -XX:-ResizeTLAB \
    -XX:FlightRecorderOptions=stackdepth=64 \
    -XX:StartFlightRecording=settings="$out/alloc.jfc",filename="$out/$version.jfr" \
    -cp "${stage}/classes:${stage}/lib/*" io.heapy.kwasm.optimizing.MainKt alloc fixed-aot plugin 12 12 1
  jfr print --events 'jdk.ObjectAllocationInNewTLAB,jdk.ObjectAllocationOutsideTLAB' \
    --stack-depth 46 "$out/$version.jfr" > "$out/$version.txt"
done
```
