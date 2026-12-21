;; Embed with the pinned wasi:http/middleware world. GET forwards to the next
;; handler, POST uses the client. A successful response is moved without buffering.
(module
  (import "wasi:http/types@0.3.3" "[method]request.get-method" (func $method (param i32 i32)))
  (import "wasi:http/handler@0.3.3" "[async-lower]handle" (func $next (param i32 i32) (result i32)))
  (import "wasi:http/client@0.3.3" "[async-lower]send" (func $client (param i32 i32) (result i32)))
  (import "$root" "[waitable-set-new]" (func $new (result i32)))
  (import "$root" "[waitable-set-drop]" (func $drop (param i32)))
  (import "$root" "[waitable-join]" (func $join (param i32 i32)))
  (import "$root" "[subtask-drop]" (func $forget (param i32)))
  (import "[export]wasi:http/handler@0.3.3" "[task-return]handle"
    (func $done (param i32 i32 i32 i64 i32 i32 i32 i32)))
  (memory (export "memory") 1)
  (global $set (mut i32) (i32.const 0))
  (func (export "cabi_realloc") (param i32 i32 i32 i32) (result i32)
    local.get 3 i32.const 32768 i32.gt_u if unreachable end i32.const 32768)
  (func $finish (result i32)
    i32.const 0 i32.load8_u
    if (result i32 i32)
      ;; This fixture forwards payload-free errors.
      i32.const 1 i32.const 8 i32.load8_u
    else
      i32.const 0 i32.const 8 i32.load
    end
    i32.const 0 i64.const 0 i32.const 0 i32.const 0 i32.const 0 i32.const 0
    call $done i32.const 0)
  (func (export "[async-lift]wasi:http/handler@0.3.3#handle") (param i32) (result i32)
    (local $sub i32)
    local.get 0 i32.const 128 call $method
    i32.const 128 i32.load8_u i32.const 2 i32.eq
    if (result i32)
      local.get 0 i32.const 0 call $client
    else
      local.get 0 i32.const 0 call $next
    end
    i32.const 4 i32.shr_u local.tee $sub
    if (result i32)
      call $new global.set $set
      local.get $sub global.get $set call $join
      global.get $set i32.const 4 i32.shl i32.const 2 i32.or
    else
      call $finish
    end)
  (func (export "[callback][async-lift]wasi:http/handler@0.3.3#handle") (param i32 i32 i32) (result i32)
    local.get 0 i32.const 1 i32.ne if unreachable end
    local.get 2 i32.const 2 i32.ne if unreachable end
    local.get 1 call $forget global.get $set call $drop call $finish))
