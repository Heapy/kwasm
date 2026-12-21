# WASI host measurements

[Stage the guests](../../wasm-tck/components/README.md) and run from a clean
checkout on a Linux x64 or Apple Silicon host with JDK 17 and Python 3.10+.

```sh
python3 benchmarks/tools/wasi_study.py
```

The [driver](../tools/wasi_study.py) needs the pre-component commit in the local
Git history. It extracts that revision into a temporary directory, adds the
same measurement module and builds both revisions with the Gradle wrapper.
The Kotlin guest is identical on both. Release Native and JVM results are
separate. See `build/wasi-study/results.md` for medians and paired changes,
and `results.json` for hashes, process measurements and individual batches.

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
