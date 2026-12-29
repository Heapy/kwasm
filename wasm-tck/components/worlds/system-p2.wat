;; Run with redirected streams. Timers are due before polling, without a wall-time threshold.
(module
  (import "wasi:cli/environment@0.2.12" "initial-cwd" (func $cwd (param i32)))
  (import "wasi:cli/terminal-stdin@0.2.12" "get-terminal-stdin" (func $in (param i32)))
  (import "wasi:cli/terminal-stdout@0.2.12" "get-terminal-stdout" (func $out (param i32)))
  (import "wasi:cli/terminal-stderr@0.2.12" "get-terminal-stderr" (func $err (param i32)))
  (import "wasi:clocks/monotonic-clock@0.2.12" "now" (func $now (result i64)))
  (import "wasi:clocks/monotonic-clock@0.2.12" "resolution" (func $resolution (result i64)))
  (import "wasi:clocks/monotonic-clock@0.2.12" "subscribe-instant" (func $at (param i64) (result i32)))
  (import "wasi:clocks/monotonic-clock@0.2.12" "subscribe-duration" (func $after (param i64) (result i32)))
  (import "wasi:clocks/wall-clock@0.2.12" "now" (func $wall (param i32)))
  (import "wasi:clocks/wall-clock@0.2.12" "resolution" (func $tick (param i32)))
  (import "wasi:io/poll@0.2.12" "[method]pollable.block" (func $block (param i32)))
  (import "wasi:io/poll@0.2.12" "[method]pollable.ready" (func $ready (param i32) (result i32)))
  (import "wasi:io/poll@0.2.12" "poll" (func $poll (param i32 i32 i32)))
  (import "wasi:io/poll@0.2.12" "[resource-drop]pollable" (func $close (param i32)))
  (import "wasi:random/random@0.2.12" "get-random-bytes" (func $bytes (param i64 i32)))
  (import "wasi:random/random@0.2.12" "get-random-u64" (func $random (result i64)))
  (import "wasi:random/insecure@0.2.12" "get-insecure-random-bytes" (func $insecure (param i64 i32)))
  (import "wasi:random/insecure@0.2.12" "get-insecure-random-u64" (func $fast (result i64)))
  (import "wasi:random/insecure-seed@0.2.12" "insecure-seed" (func $seed (param i32)))
  (import "wasi:cli/exit@0.2.12" "exit-with-code" (func $exit (param i32)))

  (memory (export "memory") 1)
  (global $heap (mut i32) (i32.const 1024))
  (func (export "cabi_realloc") (param $ptr i32) (param i32) (param $align i32) (param $size i32) (result i32)
    (local $p i32)
    local.get $ptr if unreachable end
    global.get $heap local.get $align i32.add i32.const 1 i32.sub
    i32.const 0 local.get $align i32.sub i32.and local.tee $p
    local.get $size i32.add global.set $heap
    global.get $heap i32.const 65536 i32.gt_u if unreachable end
    local.get $p)
  (func $no-terminal i32.const 0 i32.load8_u if unreachable end)
  (func $datetime i32.const 8 i32.load i32.const 1000000000 i32.ge_u if unreachable end)
  (func (export "wasi:cli/run@0.2.12#run") (result i32)
    (local $start i64) (local $a i32) (local $b i32)
    i32.const 0 call $cwd
    i32.const 0 call $in call $no-terminal
    i32.const 0 call $out call $no-terminal
    i32.const 0 call $err call $no-terminal
    i32.const 0 call $wall call $datetime
    i32.const 0 call $tick call $datetime
    call $resolution i64.eqz if unreachable end
    call $now local.tee $start call $at local.set $a
    i64.const 0 call $after local.set $b
    local.get $a call $block
    local.get $a call $ready i32.eqz if unreachable end
    i32.const 32 local.get $a i32.store
    i32.const 36 local.get $b i32.store
    i32.const 32 i32.const 2 i32.const 0 call $poll
    i32.const 4 i32.load i32.const 1 i32.sub i32.const 1 i32.gt_u if unreachable end
    i32.const 0 i32.load i32.load i32.const 2 i32.ge_u if unreachable end
    local.get $b call $close
    local.get $a call $close
    call $now local.get $start i64.lt_u if unreachable end

    i64.const 13 i32.const 0 call $bytes
    i32.const 4 i32.load i32.const 13 i32.ne if unreachable end
    i64.const 19 i32.const 0 call $insecure
    i32.const 4 i32.load i32.const 19 i32.ne if unreachable end
    call $random drop
    call $fast drop
    i32.const 0 call $seed
    i32.const 19 call $exit unreachable))
