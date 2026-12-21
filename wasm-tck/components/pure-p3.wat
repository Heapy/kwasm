(component
  (import "wasi:cli/environment@0.3.3" (instance $env
    (export "get-arguments" (func (result (list string))))))
  (import "wasi:clocks/monotonic-clock@0.3.3" (instance $clock
    (export "get-resolution" (func (result u64)))))
  (import "wasi:random/random@0.3.3" (instance $random
    (export "get-random-bytes" (func (param "max-len" u64) (result (list u8))))))
  (import "wasi:filesystem/types@0.3.3" (instance $fs
    (export "descriptor" (type (sub resource)))))
  (alias export $fs "descriptor" (type $descriptor))
  (import "wasi:filesystem/preopens@0.3.3" (instance $fs-ops
    (alias outer 1 $descriptor (type $d))
    (export "descriptor" (type $exported (eq $d)))
    (export "get-directories" (func (result (list (tuple (own $exported) string)))))))
  (core module $mem
    (memory (export "mem") 1)
    (global $next (mut i32) (i32.const 64))
    (func (export "alloc") (param i32 i32 i32 i32) (result i32)
      global.get $next
      global.get $next local.get 3 i32.add i32.const 7 i32.add i32.const -8 i32.and global.set $next))
  (core instance $mem (instantiate $mem))
  (alias core export $mem "mem" (core memory $m))
  (alias core export $mem "alloc" (core func $alloc))
  (core func $args (canon lower (func $env "get-arguments") (memory $m) (realloc $alloc)))
  (core func $res (canon lower (func $clock "get-resolution")))
  (core func $fill (canon lower (func $random "get-random-bytes") (memory $m) (realloc $alloc)))
  (core func $dirs (canon lower (func $fs-ops "get-directories") (memory $m) (realloc $alloc)))
  (core module $main
    (import "" "m" (memory 1))
    (import "" "args" (func $args (param i32)))
    (import "" "res" (func $res (result i64)))
    (import "" "fill" (func $fill (param i64 i32)))
    (import "" "dirs" (func $dirs (param i32)))
    (func (export "run") (result i32)
      i32.const 0 call $args
      i32.const 4 i32.load i32.const 2 i32.ne if unreachable end
      i32.const 0 i32.load i32.load offset=12 i32.const 1 i32.ne if unreachable end
      i32.const 0 i32.load i32.load offset=8 i32.load8_u i32.const 120 i32.ne if unreachable end
      call $res i64.eqz if unreachable end
      i64.const 17 i32.const 8 call $fill
      i32.const 12 i32.load i32.const 17 i32.ne if unreachable end
      i32.const 16 call $dirs
      i32.const 20 i32.load))
  (core instance $main (instantiate $main
    (with "" (instance (export "m" (memory $m)) (export "args" (func $args))
      (export "res" (func $res)) (export "fill" (func $fill)) (export "dirs" (func $dirs))))))
  (func $run async (result (result)) (canon lift (core func $main "run")))
  (instance (export "wasi:cli/run@0.3.3") (export "run" (func $run))))
