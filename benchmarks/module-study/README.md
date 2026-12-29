# Module AOT and JIT study

[Results and selection criteria](MODULES.md) · [Compiler contract](../../wasm-compiler/README.md) · [Fixed vector kernels](../vector-study/LOOPS.md)

The optional `:module-study` host uses the [same workloads](../src/commonMain/kotlin/io/heapy/kwasm/benchmarks/study/RegisterStudy.kt)
as the register study. `-Pkwasm.moduleStudy=true` enables the project.
The JVM generator and the staged host have separate classpaths. Only
on-demand policies add `:compiler` to the host. The platform adapters
live here so that neither Clang nor executable memory is needed by `:core`.

## Correctness

Run from the checkout root with `JAVA_HOME` pointing to JDK 17. Use an
ARM64 Mac with Xcode or Linux x64 with Clang in `/usr/bin`. The desktop
tests require permission to load local machine code.

```sh
./gradlew -Pkwasm.validatedStackChecks=true :compiler:jvmTest :gradle-plugin:test
bash benchmarks/module-study/check.sh
python3 -m unittest discover -s benchmarks/tools -p 'test_module_study.py'
```

[check.sh](check.sh) builds the measured fixtures from the VM and parses an
[additional module](src/commonTest/relocated.wat) using `WASM_TOOLS` or the
[pinned tool](../../scripts/prepare-wasm-tools.sh). It probes the native ABI
and runs the [actual generated code](src/commonTest/kotlin/io/heapy/kwasm/study/PlatformExecutionTest.kt).
The Native i32 generators must skip an i64 loop that the JVM and
Kotlin backends compile. Every backend must then enter both nested i32
loops of the next function, including the else path. The test checks
the output and fuel for each multiplier against the stepped VM. On macOS
the script runs the iOS simulator tests and links an iOS device test.
Both archives must contain ten C and LLVM loops and no JIT loader. The [pinned Core gate](../../wasm-tck/README.md#pinned-scheduled-conformance-gate)
runs each JVM manifest with eligible functions emitted as bytecode as
well as in the ordinary, stepped and deterministic VMs. The pinned workflow also sets
`-Pkwasm.tck.kotlinAot=true` to exercise generated Kotlin against the same
assertions on JVM and Native.

The integer fixtures exercise unaligned and overlapping accesses, trapping
prefixes, growth into paged memory, fuel suspension at each instruction,
and pause and cancellation at each compiled backedge. `abi.c` checks the
stencils' argument and spill slots, scalar FP arithmetic alongside a
128-bit spill with a NaN payload and negative zero, and actual page
permissions after publication. `jit.c` patches a data word in a private
writable page, changes it to read/execute and flushes the instruction
cache. Failure to acquire code leaves the loop in the VM.

## Reproduce

Use an empty run directory outside `benchmarks/module-study/build`. Each
stage rebuilds the study module and saves its own executable, build log,
guest hashes and byte counts. The two-loop comparisons need no external
Wasm files. They include the 8,192-iteration scalar filter, suspend/resume
and the arithmetic mixer. The JVM group also exercises a mutable i64 global.

```sh
study=benchmarks/module-study
inputs=build/module-inputs
run=build/module-run
groups="jvm native native-audio state jvm-life native-life jvm-alloc native-alloc"
python3 "$study/matrix.py" build "$inputs" "$run" --java "$JAVA_HOME/bin/java" --groups $groups
python3 "$study/inspect_jvm.py" "$run/jvm" "$run/assembly" --java "$JAVA_HOME/bin/java"
python3 "$study/transfer.py" "$run" "$inputs" "$run/images" --java "$JAVA_HOME/bin/java"
python3 "$study/matrix.py" measure "$inputs" "$run" --java "$JAVA_HOME/bin/java" --groups $groups
```

For the [strict build](strict/check.py), put the Kotlin 2.5.0 command-line
compiler on `PATH` and set `KOTLINC_NATIVE` to `kotlinc-native`. The two
static builds compile just the caller and the generated code. A separate
JVM with the original guest and VM libraries resumes their images. Add
`--cross-linux` to run the Linux ARM64 and x64 binaries with Docker on a Mac.

```sh
./gradlew :compiler:generateCompilerFixtures
python3 "$study/strict/check.py" "$run/vm" "$run/strict" --java "$JAVA_HOME/bin/java"
```

Copy `images/` to a second host and repeat `transfer.py` with a fresh
output directory and `--compare PATH_TO_IMAGES`. Add `--vm-only` to resume
using just that host’s `vm` stage or `--hosts native` for a Native receiver.
With only `vm` and `native` stages available, pass `--cases suspend`
to compare C, LLVM IR, Kotlin and both desktop JITs on that host.
The ordinary and JIT paths pause after the same label transfer, with the
branch paid and the PC at zero. The fuel image separately checks an
interruption inside the loop.

For the full matrix prepare the external guests once, use a fresh run
directory and omit `--groups` from both matrix commands. Use Clang and
wasm-ld with the Wasm target for the [C mixer](../fixtures/audio/mixer.c).

```sh
mkdir -p "$inputs"
cp "$(scripts/prepare-benchmark-upstreams.sh)" "$inputs/coremark.wasm"
python3 "$study/guests.py" "$inputs"
clang --target=wasm32 -msimd128 -O3 -nostdlib -c benchmarks/fixtures/audio/mixer.c -o "$inputs/mixer.o"
wasm-ld --no-entry --export=buffer --export=mix "$inputs/mixer.o" -o "$inputs/mixer.wasm"
```

[guests.py](guests.py) needs commit `db9bc2f` locally. The WAT and UI guest
compiles part of this repository, so building today's sources changes the
input. The script extracts the pinned tree in a temporary directory, applies
the five [IR changes](guest.patch) present at capture and checks all three
SHA-256 hashes before copying any files. Existing inputs must agree. For
the earlier register-calls guest, run
`python3 "$study/guests.py" build/register-inputs --register-calls`.
That run skips the patch. Keep any measurements on different binaries separate.

To count accepted bodies without executing any of them, run the survey
after staging the guests. It visits all loop locations, including those
inside a function refused by the module compiler. The counts measure
syntactic eligibility. Only runtime counters show actual coverage.

```sh
./gradlew -Pkwasm.moduleStudy=true -Pkwasm.moduleInputs="$inputs" \
  -Pkwasm.moduleCases=scalar,state,suspend,audio,audio-simd,coremark,guest,kotlin,fib,cli,mixer,procedures,binding \
  :module-study:surveyLoops
cat "$study/build/reports/loop-survey.csv"
cat "$study/build/reports/jvm-loops.csv"
cat "$study/build/reports/loop-frames.csv"
```

[JVM layouts](results/jvm-loops.csv) record each static class size, its
root and all potential entry and exit locations as `body@pc`. A path is
a sequence of control opcodes' PC values starting at the function body.
The bitwise complement of an `if` PC denotes its else branch. An inner
header may occur in multiple classes. Count the bytes of a class only
when a request for its root actually succeeds.

The [original survey](results/survey.csv) predates support for paths
inside `try_table`. To isolate enumeration, compare the [current survey](results/survey-try.csv)
with another build after applying [skip-try.patch](skip-try.patch) in
a separate worktree. This control retains the body count but withholds
paths inside `try_table` from all generators. Compare the two reports
with identical case order and guest bytes.

[The matrix](matrix.py) specifies the cases, policies, binaries and hosts
for each comparison. The following policies define the main contrasts.

| Policy | Generated code and selection |
|---|---|
| `vm`, `kernels` | Same binary with the register VM alone or with platform vector loops installed |
| `baseline`, `kotlin` | Kotlin AOT without and with the three loop passes |
| `globals`, `module` | Kotlin with global promotion or interprocedural passes, respectively |
| `closed`, `inner` | Closed-loop filter applied to functions or to individual loops |
| `pgo`, `trained`, `hot` | Profiled versions of `kotlin`, `module` and `closed` under the same 16 KiB method budget |
| `class`, `jit`, `jit-closed` | Direct JVM classes, hidden classes or hidden classes restricted to closed loops |
| `c`, `llvm` | Static C or LLVM IR compiled into the Native executable |
| `clang`, `patch` | On-demand C compilation or machine-code templates on desktop Native |
| `portable` | Kotlin AOT for the deterministic export-entry recovery comparison |

The C and LLVM adapters pass every addressable loop to the same module
compiler as `inner` with the configured byte budget. Each static entry
uses its own symbol and table slot. Both JIT hosts walk the same paths
and arm them independently of guest names. The original matrix used
single-loop Native fixtures. General enumeration produces byte-identical
C, LLVM and registry sources for all three.

The [training run](train.py) uses a separate compiler seed, viewport,
scroll offset and interpolation step. JVM and Native must agree on every
training counter before the generator accepts the profile.

`stage.py` and `measure.py` can also run one custom
comparison. Use `--artifact policy=directory` relative to the run directory.
To recompute paired changes against Kotlin from an existing report use

```sh
python3 "$study/publish.py" "$run/results/native" "$run/against-kotlin.csv" --reference kotlin
```

[Single-guest builds](single.py) isolate delivery and startup costs. Run
these after preparing the same inputs with the matrix. Use an otherwise
idle host. Each build group stages one binary per policy, guest and host
and exports medians and paired changes against both VM and Kotlin.

```sh
python3 "$study/single.py" build "$inputs" "$run"
python3 "$study/single.py" measure "$inputs" "$run" --java "$JAVA_HOME/bin/java"
python3 "$study/single.py" lifetime "$inputs" "$run" --java "$JAVA_HOME/bin/java"
```

Each guest binary appears in one [build group](single.py) per host.
Compiler, layout and scroll share a binary. Add `--groups jvm native
native-audio` for the scalar, suspendable and arithmetic loops. The two
state groups also compare global promotion. Lifetime measurements cover
every case except the single-use CLI. The build first stages all packages
in forward and reverse order, then extends each series to four trials.
It can resume with the same checkout, options and inputs. `--rounds 2`
stops after the first pair for a quick build check. Check the `rounds`
field before interpreting partial results.

Start each new measurement in a fresh directory. `single.py measure` and
`single.py lifetime` save the process counters alongside each completed log.
To continue an interrupted series, repeat the command with `--resume`.
It revalidates the run settings, guest and artifact digests, exact commands
and log contents before reusing trials. Archive a partial log that has
no corresponding `.process.json` before retrying its process. The main
matrix keeps the kernel control for every workload.

### Time spent compiling on demand

Apply [jit-cost.patch](jit-cost.patch) to a copy of the exact source used
in the full matrix. Set `probe` to that copy. Keep the uninstrumented
executables and their reports unchanged. Run from the main checkout with
the same `inputs` and `run`.

```sh
(cd "$probe" && git apply --no-index - < "$OLDPWD/$study/jit-cost.patch")
out="$run/jit-cost"
python3 "$study/stage.py" "$inputs" "$out/jvm" --root "$probe" --hosts jvm \
  --cases scalar state suspend audio coremark --policies jit jit-closed
python3 "$study/stage.py" "$inputs" "$out/native" --root "$probe" --hosts native \
  --cases scalar suspend audio --policies patch clang
python3 "$study/jit_cost.py" "$inputs" "$run" "$out" "$out/samples" --java "$JAVA_HOME/bin/java" --resume
```

Each process decodes and runs the same guest twice in fresh stores sharing
one application code cache. The [reader](jit_cost.py) compares both with the
ordinary matrix breakdown, including fuel, result, snapshot, compiled entries,
exits, cache occupancy and bytes. It rejects a repeated build or a change
of requested sites. `buildNs` covers the successful compiler calls through
emission. `loadNs` covers defining the hidden class or producing and binding
executable Native code, including the Clang invocation when selected.
`hitNs` and `declinedNs` include the entire lookup for those requests.
`totalNs` includes all synchronous cache requests through publication, outside
the cost of arming a loop, entering the code and formatting the trace.

`jit-requests.csv` gives one row per pass and process. `jit-cost.csv` gives
medians, paired change against the indicated generator, and second-pass
change against the first pass in the same process. Other host state also
warms between passes. Use the uninstrumented lifetime series for deployment
decisions. JVM class definition precedes any subsequent HotSpot compilation.

### Fresh stores and rejected requests

Use two fresh copies of the same sources in `before` and `probe` and the
same matrix and guest bytes as above. Both builds use the [store driver](stores.patch)
and disable timing counters. Both enumerate the module's loops and request
code after eight paid backedges. On Native this includes loops outside the
stencil subset. Only `probe` includes [retry.patch](retry.patch), a
single-threaded experiment confined to one process and backend.
The 256-entry FIFO stores only structural rejections of these built-in
generators by full code key. It never records an expired budget, failed
load or concurrent build. It has no production invalidation protocol.

```sh
root=$PWD
out="$run/retry"
for src in "$before" "$probe"
do
  (cd "$src" && git apply --no-index - < "$root/$study/stores.patch" &&
    git apply --no-index - < "$root/benchmarks/optimizing/counters.patch")
  dest="$out/control"
  if [ "$src" = "$probe" ]
  then
    (cd "$src" && git apply --no-index - < "$root/$study/retry.patch")
    dest="$out/experiment"
  fi
  python3 "$study/stage.py" "$inputs" "$dest/jvm" --root "$src" --hosts jvm \
    --cases scalar coremark compile scroll kotlin --policies jit jit-closed
  python3 "$study/stage.py" "$inputs" "$dest/native" --root "$src" --hosts native \
    --cases scalar coremark compile scroll kotlin --policies patch
done
python3 "$study/retry.py" "$inputs" "$run" "$out/experiment" "$out/samples" \
  --baseline "$out/control" --java "$JAVA_HOME/bin/java" --resume
```

[retry.py](retry.py) checks two fresh stores in a separate process per
policy. The VM result and exact fuel must match the initial matrix.
The [site trace](results/retry-sites.csv) comes from `--proof-only` or
the proof phase of a full run. Each row gives the request position,
absolute function index, body identifier, first decision and four
decisions on reuse. `precheckPosition` records the new position when
known refusals move to installation. Positions start at zero. Body
identifiers are local to the current revision and input.

The four JIT variants in the experimental build must agree on every requested site, compiled
charge, entry, exit and cache size. Each emitted site must hit in the
second store. Only earlier structural refusals may be skipped. The
first three JIT variants must also keep the same register entry count.
Prechecking can change which functions enter the register VM.

The two original controls have no retry logic or request callbacks.
Their compiled charge, entries, exits, register entry count and retained
code must agree with the corresponding VM and stock paths in the probe.
The original rows leave request counts and reasons blank. Repeat all
seven policies in fresh processes without profiling. Each process decodes
once and installs code separately for every store.

| Policy | Treatment of an earlier refusal |
|---|---|
| `original-vm` | Unmodified register VM |
| `original` | Unmodified compiler and shared cache |
| `vm` | Experimental build with no loops armed |
| `stock` | Original cache algorithm in the experimental build |
| `disabled` | Experimental lookup with the rejection cache disabled |
| `bounded` | Check the rejection cache after the eighth paid backedge |
| `precheck` | Skip arming a rejected site at installation |

`firstNs` includes decoding. `repeatNs` sums creation, installation,
link, one call and close for all remaining stores. `linkNs` and `runNs`
sum only their respective phases in those later stores. The process measurement
also includes host startup, output checks and cache disposal. The `group`
column identifies the backend. Check order sensitivity against each
control before interpreting timing differences. Each `totalNNs` column is
the time through N fresh stores, including one decode and N invocations
with new instances. `startedNs` and `load` record the start time and
one-minute host load before launch. The crossover tool calls each store
one call. The first comparison checks both VM builds. The second checks
the benefit from skipping refusals against the original and disabled JIT.

```sh
for ref in original-vm original vm stock disabled
do
  python3 benchmarks/tools/process_order.py "$out/samples/retry-processes.csv" \
    "$out/samples/retry-$ref.csv" --reference "$ref" --metrics process totalNs repeatNs firstNs linkNs runNs instructions
done
python3 benchmarks/tools/process_order.py "$out/samples/retry-processes.csv" \
  "$out/samples/retry-vm-stores.csv" --crossover --reference vm --original original-vm
python3 benchmarks/tools/process_order.py "$out/samples/retry-processes.csv" \
  "$out/samples/retry-jit-stores.csv" --crossover --reference disabled --original original
```

### Shared hosts

Use `python3 benchmarks/tools/process_order.py "$out/samples/retry-processes.csv" "$out/delays.csv" --delays`
to find groups with unusually large differences between elapsed and process
CPU time. A process is flagged when elapsed time exceeds CPU time by both
500 ms and 50%. The two cutoffs keep tiny gaps and low relative overhead
out of the classification. CPU time sums threads and may exceed wall time.
A gap may include I/O and waits inside the runtime. It cannot identify the cause.

For a separate confirmation, pass a fresh output directory to the same
`retry.py` command and add `--repeat-delayed "$out/samples"`. The runner
checks the existing build and proof receipts and takes new timings for
every policy in each flagged host, guest and backend combination. Keep
both complete series, including long observations. Report them separately.

For a fresh process in the store comparison, region timings or compiler
study, set `KWASM_STUDY_MAX_LOAD` to an optional ceiling on one-minute
load average. The launcher checks every five seconds before starting a
new process. Waiting is outside the measurement. It does not filter
completed observations. Report the ceiling and the recorded load. A quiet
start cannot exclude interference during the run, so compare paired
intervals and the effects by launch order.

### Excluding incompatible frames before arming

The extra experiment uses the same `before` control and the patched
`probe` tree from the fresh-store test. Leave both sets of measured
binaries intact. Apply [admission.patch](admission.patch) to the probe
sources and stage a new distribution. This adds an arm with the
generator passed to `module.visitLoops`. It keeps no rejection history.
A store with zero eligible loops still executes the entire guest.

```sh
(cd "$probe" && git apply --no-index - < "$root/$study/admission.patch")
frames="$out/admission"
python3 "$study/stage.py" "$inputs" "$frames/host/jvm" --root "$probe" --hosts jvm \
  --cases scalar coremark compile scroll kotlin --policies jit jit-closed
python3 "$study/stage.py" "$inputs" "$frames/host/native" --root "$probe" --hosts native \
  --cases scalar coremark compile scroll kotlin --policies patch
python3 "$study/retry.py" --frames "$inputs" "$run" "$frames/host" "$frames/samples" \
  --baseline "$out/control" --java "$JAVA_HOME/bin/java" --resume
```

All five arms get new timings. `original-vm` and `original` use the
control, `vm`, `stock` and `frames` share the new build. Compare
`frames` with `stock` and `original` for JIT overhead, then with both
VM controls for deployment. Repeat the order and crossover checks above
on `admission-processes.csv`, replacing `disabled` by `stock` for the
JIT reference. The same delay rule and `--repeat-delayed` apply.

The diagnostic pass checks armed sites on both stores. Each request
retained in `admission-sites.csv` must keep its order and outcome.
All successful builds must survive. Fuel, compiled work, exits and
resident code are compared against the unfiltered policy. A store with
no sites must also match both VM register counts. The static survey
records [frame candidates](results/loop-frames.csv) and tries compilation on
all paths independently of admission. The pinned JVM TCK additionally
tries all filtered paths with six generators.

## Combined reports

Run `python3 benchmarks/module-study/archive_check.py benchmarks/module-study/results`
to verify the archived CSVs alone. It checks round order, the guest and entry
image hashes across trials, phase sums, medians, paired effects and every
additional contrast in `relative.csv`. The checks use the per-process timings
and build receipts in the tables. The original logs are needed to verify
output, fuel, allocation probes and coverage counters. Add `--stores` to
check the JIT rejection study against the same guests. This checks all
seven arms, launch chronology, prefix costs, paired effects, crossover
counts and the exact selection of fresh confirmation groups. Use `--frames`
to include both rejection and admission trials and check site traces
against the static survey.

[Collate](collate.py) the full matrix and single-guest reports into
`calls.csv`, `builds.csv`, `entry.csv`, `allocations.csv` and `lifetime.csv`.
`DELIVERY.md` joins each single-guest run to the measured build by
platform, artifact, module hash and policy. It lists recovery times separately.
`processes.csv`, `build-pairs.csv`, `entry-processes.csv` and
`lifetime-processes.csv` retain the
individual observations for these comparisons. Pair by target, group, host,
case (or guest) and zero-based round. Position is the launch slot within a
round. Cumulative durations on one row share a process. Do not treat them
as independent samples. Collation rechecks every build receipt and rebuilds
the entry and lifetime intervals from the logs. For checkpointed processes
it verifies log digests, the operation, policy, guest and the recorded process
metrics. `startedNs` is wall time since the Unix epoch in nanoseconds.
`load` is the one-minute host load just before launching, sampled outside
the timed interval. Separate restore processes have their own launch columns.
Lifetime resource counters cover the whole process through the final call.
For these same processes, `decodeNs + linkNs + coldNs = total1Ns`.
`afterFirstNs` covers calls two through the last measured call, if any.
Decode precedes policy installation. Use that phase to check for differences
already present before a guest could enter accelerated code.
Measurements stay in their assigned round regardless of load.
Missing counters and conditions in earlier series stay blank.
`relative.csv` gives additional paired effects against Kotlin, against the
full interprocedural passes and against the matching unprofiled policy.
The JVM matrix compares direct classes with baseline Kotlin with the
three loop passes disabled on both. The same-round contrasts also compare
hidden with static classes, LLVM IR,
Clang and templates with static C, templates with Clang and the alternatives
for closed loops. A `total256Ns` row compares cumulative time to 256 calls.
A policy may beat the VM well before it beats a static generator.

[`warmup.csv`](results/warmup.csv) shows what happened between two such
observations. The first call includes decode and link. For each later
interval `first..last`, subtract the two cumulative times **within each
process** before dividing by the number of calls. `nsPerCall` is the
median of those per-process means. Changes are paired against the VM.
The percentage interval uses log ratios. `deltaNs` and its bounds use
arithmetic differences. These disjoint batches within a run share one
process, so a sequence of batches is not a set of independent replicates.

[`crossover.csv`](results/crossover.csv) checks the lifetime threshold
`offFrom` against the individual process pairs. `blockCheckedFrom` also
requires the upper bound from forward/reverse blocks to stay negative
at that count and every later point. `linkFrom` and `linkBlockFrom` repeat
both checks after subtracting the decode time of each individual process
from all its cumulative times. This isolates a sensitivity to costs before
installation. Keep the full measurement for deployment decisions. `executed`
indicates a positive charge in the selected tier.
The first and last differences are
paired arithmetic means in ns. `offMaxLossNs` is the largest observed
positive mean excess over the VM at any measured lifetime. A zero here
does not rule out a loss on another run. These exploratory maxima and
pointwise intervals carry no simultaneous confidence guarantee.

[`amortization.csv`](results/amortization.csv) uses the single-guest builds
to ask a separate question. How many equally long cold sessions pay for
one clean or incremental build? A session runs from decode through the
indicated number of calls. For CLI it covers the whole process. At each
measured length, let `B` and `S` be the **mean paired differences** against
VM in build and session time, in ns. Each comparison uses its own rounds.
The first positive integer `k` for which `B + k × S < 0` and stays negative
is `max(1, floor(B / -S) + 1)` if `S < 0`. Otherwise the field is empty.
Kernel selection shares the VM package, with exactly zero build difference.
The `executed` flag requires fuel charged to compiled code or kernels.
Keep the paired observations for `executed=0` to quantify installation and
measurement effects. Exclude these from claims of compiler speedup.

The `UpperSessions` suffix replaces both differences with their upper
Student bounds. Each is a one-sided 97.5% bound, giving approximately
95% joint coverage for one build type and one fixed session length by
the union bound. Build noise can make that estimate much larger or leave
it empty. This adds time on the same host, assumes repeated use of one
artifact and excludes distribution cost. It does not extrapolate to
unmeasured lengths or combine different modules.

[`order.csv`](results/order.csv) checks the primary change against [the process rows](../tools/process_order.py)
and splits it by whether the candidate ran before or after its control.
[`build-order.csv`](results/build-order.csv) applies the same check separately
to clean and edited builds against both the VM and each matched generator.
Its `case` is the guest package, shared by all exports in that build.
The `blockLow` and `blockHigh` columns recompute the interval on adjacent
forward/reverse rounds, averaging log ratios within each two-round block.
This cancels a steady trend in log time per launch, but leaves only two
blocks for a four-round pilot. Use this as a sensitivity check. Keep all
observations, including time lost to host contention.

`repeatability.csv` compares the two package layouts on identical inputs,
work and warmup schedules. Each change uses its own VM and process pairs.
Compare cold and reused recovery independently where both runs include
mid-loop restoration. For `total<N>Ns`, compare cumulative time through the
same measured call count in both lifetime series, including preparation.
Match each lifetime to its own matrix group. When the call limits differ,
only their overlap contributes. `faster` and `slower` require both 95% intervals on the same side of zero
and matching counts of charged work, entries and exits. Opposite intervals
are flagged separately. Here `executed=1` requires optimized work in both
layouts. This checks sensitivity to packaging and the
measurement window. It does not pair across experiments or pool samples.
The script checks guest digests, metered work and image identity across
comparisons. It rejects missing policies and incomplete lifetime series.

```sh
python3 "$study/collate.py" "$run" "$run/tables" --target macosArm64
python3 benchmarks/tools/process_order.py "$run/tables/lifetime-processes.csv" "$run/startup.csv" \
  --metrics decodeNs linkNs coldNs total1Ns afterFirstNs
```

For another Native host stage the VM in `$other/vm/native` and the
`native` group in `$other/full/native`. Cross-builds use
`-Pkwasm.moduleNative=linuxArm64` or `linuxX64` for the mixed executable.
Set `KWASM_CC`, `KWASM_AR` and `KWASM_SYSROOT` for the target toolchain.
Both executables need the same Wasm inputs. To select a user-mode
emulator, set `KWASM_NATIVE_RUNNER` to its executable path. The Native
host becomes its first argument. Process time and RSS then include
the emulator. On the receiving host run

```sh
set -- --hosts native --cases scalar suspend --policies vm kotlin c llvm clang patch --artifact vm=vm
python3 "$study/measure.py" "$other" "$inputs" "$other/comparison" "$@" --restores
python3 "$study/lifetime.py" "$other" "$inputs" "$other/life" "$@"
```

Add `--native linuxArm64 "$other"` to the collation command for that
directory. Each additional target must have its own label.

For the [default VM comparison](results/regression.csv), stage each
checkout as in [the main regression checks](../EXECUTION.md#main-regression-checks)
and run `benchmarks/tools/regression_pairs.py` with `--blocks 2` and
the two roots. For an interrupted regression run, add `--resume` with
the same binaries, guest, driver and launch schedule. The driver validates
completed process directories, archives partial ones and reruns only the
unfinished trials. Use `--report` for offline checks on a complete archive.
A fresh series records `launches.csv` with the actual order, host load
and all five measurements in ms/op. The optional `KWASM_STUDY_MAX_LOAD`
check runs before each trial. `elapsedNs` covers the entire invocation,
including JMH startup or the Native list command. Compare per-operation
times for these fixed-duration tests. A restart requires a continuous
prefix of completed trials.
The second series adds `--hosts jvm --cases
jsonParseCheckpointEnabled localTransferCheckpointEnabled --blocks 4`
and a fresh output directory. Keep both summaries.

## Interpretation

* A trial starts a fresh process. Success requires matching SHA-256, result,
  guest heap counts, snapshot bytes and total metered work. The host checks
  the output buffers after timing. Synthetic cases must enter the requested
  code. A real guest can have zero eligible functions.
* The first invocation follows decode and setup. Native uses three warmup
  batches. JVM uses 16, except SIMD audio (4), Fibonacci and CoreMark (8),
  linked Kotlin/Wasm (12), procedures and binding (48). Seven measured
  batches follow. Work per batch is [fixed per case](measure.py) before
  starting any process. `warmNs` is the mean per operation
  within each process, then the median across processes. The CLI runs once.
  `opsPerSecond` is the reciprocal of the median in seconds. Wall time
  `process` and CPU time `processCpuNs` in ns, peak `rss` in bytes and retired `instructions`
  cover that whole process. Missing hardware counters stay blank. The process timer
  includes input and output. `setupNs` adds decode, link and `coldNs`.
  The Darwin instruction sample reads the host PID. We do not add separate
  counters from compiler subprocesses. For on-demand Clang, use elapsed time
  to include external compilation.
* Policy order rotates and reverses in pairs. `Pct`, `Low` and `High` are
  the geometric mean paired change and approximate 95% Student interval on
  log ratios across processes. Negative time changes favor the candidate.
  [The shared harness](../vector-study/study.py) keeps trial pairs intact.
* `breakdown` runs separately with fuel. `source` counts paid Wasm
  instructions. `outsideVmPercent` gives the share completed by
  `compiled` code and `kernels` together. `entries` includes kernel calls
  and compiled entries. `exits` counts
  compiled exits to the dispatcher. `cacheBytes` counts
  retained JIT class files, mapped pages or Clang libraries. `code`, `scratch`
  and `sites` describe the register VM. `live` and `allocated` refer to the
  guest heap. Build reports give standalone delivery sizes.
* Additional phase samples run after the throughput samples. A fresh store
  on a warm host measures link, first and next call. UI latency ends on
  the first placement import. Server phases time parking, restoration and
  resumption. With `--restores` a new process loads the same image twice,
  once with a cold cache and then with a new store sharing the module and
  application code cache. The cold and reused timers separate setup,
  restore and resume, including any compilation on a later backedge.
  `coldRecoveryNs` and `reusedRecoveryNs` sum those phases within the
  process before pairing. They exclude loading the image from disk and
  waiting for a host request. When available, `recoveryProcessNs`,
  `recoveryCpuNs`, `recoveryInstructions` and `recoveryRss` cover the entire
  additional process, including both recoveries.
* [Export-entry recovery](recovery.py) covers the other guests in
  deterministic mode. The `entry` group pauses after argument transfer,
  compares the whole image across policies and targets, then starts a
  fresh process with that image. Restore timing starts after reading the
  file and linking the receiving instance, including WASI or UI bindings.
  A second store reuses the process and decoded module. Resume timing
  ends when the export returns or the CLI exits. Output validation follows.
  `coldContinueNs` and `reusedContinueNs` sum restore and resume within each
  process on the linked instance. The entry study did not record setup.
* `lifetime.py` times decode through the Nth call with no preheating.
  It samples powers of two through 32,768 on JVM and 16,384 on Native
  for the small loops, 512 for procedures and 64 for CoreMark. On both
  targets the schedule ends at 16,384 for UI and SIMD, 128 for the
  compiler workload, 32 for the linked Kotlin suite and 8 for recursive
  Fibonacci (2,692,536 dispatcher exits per compiled call).
  `throughCalls` in the combined call table is the last measured count.
  `fasterFrom` is the first power of two with a negative upper bound
  for cumulative time versus the VM at that count and every later sample.
  A match only at the last sample has no later confirmation. Empty fields
  mean no series or no such crossing. The delivery table marks crossings
  with no optimized work as VM only. This is a descriptive comparison
  with pointwise intervals. It excludes host build time.
  Allocation trials use seven samples after warmup and subtract an empty
  probe. JVM reports current-thread bytes. Native reports managed objects
  from consecutive GC sweeps, rejecting a collection within the batch.
* A build pair cleans only the study project with dependencies prebuilt
  and the Build Cache off, then appends a valid empty custom section and
  rebuilds incrementally. AOT output must contain the changed digest. A
  VM or JIT host reads the guest externally. Sizes include the original
  guest plus the JVM classpath or the Native release executable. Every
  comparison host includes the benchmark driver, WASI and vector library.
  The JVM driver starts with the Vector API flag even when the policy
  leaves kernels disabled. The base runtime has no such requirement.
  Toolchains, system libraries and debug bundles are excluded.
* `generationNs` and `editGenerationNs` measure the emitter inside the
  generator JVM, excluding guest decode and file writes. `emittedBytes`
  counts its Kotlin sources, JVM class files, C or LLVM IR. `sourceBytes`
  also includes registry and dispatch files. `codeBytes` counts all JVM
  host classes or the entire Native executable.
* `guestCodeBytes` counts staged class files for Kotlin method chunks
  (including their registration helpers) or direct class files. On Native
  it estimates linked guest text from `nm -n` spans for generated functions
  and wrappers, including alignment to the next text symbol. Missing symbols
  leave the field blank. A VM or JIT host ships zero guest-specific code.
  Compare full delivery `bytes` for the net cost of changing policy.
