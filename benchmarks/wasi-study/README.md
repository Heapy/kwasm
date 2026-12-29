# WASI host measurements

[Measured costs and paired changes](../../wasm-tck/components/RESULTS.md#host-costs)
include the [Linux x64](77750dc/linuxX64.json) and
[macOS arm64](77750dc/macosArm64.json) samples for revision `77750dc`.
To recalculate a report from its process samples, run from the project root.

```sh
PYTHONPATH=benchmarks/tools python3 - <<'PY'
import json
from pathlib import Path
from wasi_study import report, summarize

for path in sorted(Path("benchmarks/wasi-study/77750dc").glob("*.json")):
    results = json.loads(path.read_text())
    results["summary"] = summarize(results["data"])
    print("\n".join(report(results)))
PY
```

## Reproduce the measurements

[Stage the guests](../../wasm-tck/components/README.md) and run from a clean
checkout on a Linux x64 or Apple Silicon host with JDK 17 and Python 3.10+.

```sh
python3 benchmarks/tools/wasi_study.py
```

The [driver](../tools/wasi_study.py) needs the pre-component commit in the local
Git history. It extracts that revision into a temporary directory, adds the
same measurement module and builds both revisions with the Gradle wrapper.
The Kotlin guest and Preview 1 call path in the harness are identical. The
candidate host also links the component support used by the other workloads.
Its process RSS includes that configuration. These measurements do not
isolate the cost in a host which depends only on `:core` and `:wasi`.
Release Native and JVM results are separate. See `build/wasi-study/results.md`
for medians and paired changes, and `results.json` for hashes, process
measurements and individual batches.

* Cold starts a fresh process for a single verified operation, including guest
  I/O, decoding and exit. It leaves the OS page cache in its normal state.
* Warm starts a separate process, drops four batches, then takes the median of
  seven batches. Commands instantiate a decoded guest per call. HTTP uses an
  in-process handler with 4096-byte and 262,145-byte echo bodies. The larger
  body spans four 64 KiB chunks and one final byte, with a different pattern
  in each chunk. The CLI stream guest copies 13 bytes to two outputs.
* Peak RSS comes from `wait4` on each process. Snapshot sizes are measured in
  separate processes, checking byte equality after restore and recapture.
  Preview 1 pauses on entry to `_start`. Components are idle after instantiation.
* Only Preview 1 has a baseline. Each pair alternates which build runs first.
  Approximate 95% intervals use paired log ratios across independent processes.
  Shared runners and short samples make these measurements descriptive.

## Compare two component runtimes

Use two checkouts with identical measurement drivers. `--base-tree` enables
paired comparisons for every guest. Without that option the earlier
Preview 1 comparison above uses the archived pre-component baseline.
Run both builds from the same directory and keep the suite fixed.

```sh
python3 benchmarks/tools/wasi_study.py --suite "$suite" \
    --base-tree "$before" --candidate-tree "$after" --output build/wasi-pair
```

The report identifies each tree by a digest over the five runtime modules'
sources and build scripts. A pair contains one process per revision per
mode, reversing the order on alternate rounds. CPU time and instructions
cover the entire process, including warmup in the steady-state process.
Warm time per call uses the median of seven timed batches. The summary
omits instruction counts if the OS did not report them in every process.

For the two-checkout comparison, repeat the same command with `--resume`
after interruption. Each cold, warm and snapshot process has a separate
log and a completed-process record. The driver validates the settings,
input and executable hashes, command line and log digest before reuse.
Move aside an incomplete log without a record after inspecting it. Use a
fresh directory if the program, suite or protocol changed. The temporary
pre-component checkout is rebuilt for each legacy comparison.

`coldStartedNs` and `warmStartedNs` record the launch time in nanoseconds
since the Unix epoch. Load averages are sampled before timing. `warmProcessNs`
includes setup, warmup and exit, while `warmNs` measures one warmed operation.

## Live service, capture and cold restore

Use a separate checkout for this driver. Prepare the guest
[suite](../../wasm-tck/components/README.md) and [transfer evidence](../../wasm-tck/README.md#transfer-snapshots)
with `--http` from the same revision. The evidence directory contains
`http-requests.json`, `http-p2.bin` and `http-p3.bin`.

```sh
python3 benchmarks/tools/service_cost.py "$suite" "$evidence" "$out" --root "$checkout" --verify
python3 benchmarks/tools/service_cost.py "$suite" "$evidence" "$out" --root "$checkout" --resume
```

To isolate a snapshot format change, pass `--base-tree "$old"` and
`--base-evidence "$oldImages"` to both commands. Use the same driver and
guest bytes on both sides. Each revision has its own TCK image hashes.
The script checks that the fuel balances and the ordered import traces
match across revisions, then pairs each mode with its counterpart.
A `previous-` reference denotes the earlier runtime.

[Each operation](src/services/kotlin/io/heapy/kwasm/benchmarks/wasi/ServiceCost.kt)
instantiates a new service, performs two different POST requests, checks
the body and status, finishes any outstanding guest work and closes the
service. `live` keeps the instance between requests. `save` also captures
an image after the first request. `restore` closes the original and uses
the image to serve the second request in a fresh Store. No file I/O is
needed for the handoff. The decoded component is available on both sides.

Before timing, an independent process checks the input digest, remaining
fuel after each request, final image digest and, where applicable, the
intermediate image size and digest against the TCK. Timings exclude these
extra captures and the call observer. Eight rounds rotate and reverse the
launch order. Cold time covers the process. Warm time covers a complete
operation on a reused host after four warmup batches. The summary gives
paired changes against `live` and the extra cost of `restore` against
`save`, with 95% intervals on both ratios and absolute differences.
