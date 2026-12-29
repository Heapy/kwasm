;; kwasm sets the I/O limit to zero. Wasmtime supplies a writable stdout.
;; In both cases consume the result, and release owned resources once.
(module
  (import "wasi:cli/stdout@0.2.12" "get-stdout" (func $stdout (result i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.check-write" (func $capacity (param i32 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]output-stream" (func $close (param i32)))
  (import "wasi:io/error@0.2.12" "[method]error.to-debug-string" (func $debug (param i32 i32)))
  (import "wasi:io/error@0.2.12" "[resource-drop]error" (func $drop (param i32)))
  (import "wasi:filesystem/types@0.2.12" "filesystem-error-code" (func $fs (param i32 i32)))
  (import "wasi:http/types@0.2.12" "http-error-code" (func $http (param i32 i32)))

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
  (func (export "wasi:cli/run@0.2.12#run") (result i32)
    (local $out i32) (local $err i32)
    call $stdout local.tee $out i32.const 0 call $capacity
    i32.const 0 i32.load8_u
    if
      i32.const 8 i32.load8_u if unreachable end
      i32.const 12 i32.load local.set $err
      local.get $err i32.const 0 call $debug
      i32.const 4 i32.load i32.eqz if unreachable end
      local.get $err i32.const 0 call $fs
      ;; some(message-size)
      i32.const 0 i32.load8_u i32.const 1 i32.ne if unreachable end
      i32.const 1 i32.load8_u i32.const 17 i32.ne if unreachable end
      local.get $err i32.const 0 call $http
      i32.const 0 i32.load8_u if unreachable end
      local.get $err call $drop
    end
    local.get $out call $close
    i32.const 0))
