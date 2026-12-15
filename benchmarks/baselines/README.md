# Performance baselines

No measured score is checked in here yet.

The manual Performance workflow offers a `compare_with_main` input. When
selected, the workflow resolves `main` once. Each runner measures this revision
and the candidate with the same fixture. The workflow saves both commit IDs,
the raw baseline measurements and the normalized report under
`performance/history/<target>/` in the performance artifact.

The external comparison runs first. Separate Gradle invocations finish both
builds before collecting the history profiles. For the manual history
comparison, each runner measures one workload at a time in the fixed order
**ABBA BAAB BAAB ABBA**. A is main and B is the candidate. A full profile
with five consecutive JVM forks per workload put corresponding measurements
about 13 minutes apart. Even complete alternating Native profiles could put
more than two minutes between start times for a given workload. Here all
sixteen processes finish that workload before starting the next one.

The index sums, squared index sums and cubed index sums match between
versions. This balances drift through cubic order in round number, though
a busy shared runner can still skew results. Gradle can reuse its daemon
and configuration cache to launch the processes. The build cache is disabled.
Each launch must produce a fresh report containing just the requested
workload. Unexpected workloads are errors, including any newly added ones.
Keep the list in `scripts/measure_benchmark_history.py` in sync with the
benchmarks selected by the main configuration.

Each round uses one process per workload with three one-second warmups and
five one-second measurements. On JVM the same init script configures both
revisions to use one JMH fork per round and foreground JIT compilation
(`-Xbatch`). This gives eight independent forks per workload per version.
External and standalone profiles keep their original JVM settings.

`rounds/<number>-<version>/<workload>/` retains every raw report. The gate
compares the arithmetic means of all eight process scores per workload (40
measurements per version). The approximate 95% error half-width uses the
[Student t critical value](https://www.itl.nist.gov/div898/handbook/eda/section3/eda3672.htm)
for seven degrees of freedom times the standard error of those eight scores.
The same 10% limit applies to every workload regardless of uncertainty.
There are no drops or score-based retries.

With the input off, self-history reports `bootstrap`. The workflow never
uses a cached time from another runner as a baseline. To compare on a stable
local machine, supply the matching normalized report through
`-Pkwasm.benchmark.baseline=/absolute/path/to/current-<target>.json`.

`external-unmeasured.json` is deliberately an empty, machine-readable state.
It must not be interpreted as a passing Chasm or Chicory comparison. Add
records only after running the pinned commits in `../upstreams.lock.json` on
the same machine and under the same harness settings as kwasm. Every record
must satisfy `external-comparisons.schema.json`.

Wasmtime/Cranelift evidence is deliberately separate and informational. A
generated `compiled-reference-<target>.json` must satisfy
`compiled-reference.schema.json`; it is not an external-comparison record or
an input to a performance gate.
