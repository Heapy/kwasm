(component
  (core module $memory (memory (export "m") 1))
  (core instance $mem (instantiate $memory))
  (alias core export $mem "m" (core memory $m))
  (type $bytes (stream u8))
  (core func $new (canon stream.new $bytes))
  (core func $write (canon stream.write $bytes async (memory $m)))
  (core func $cancel (canon stream.cancel-write $bytes))
  (core func $end (canon stream.drop-writable $bytes))
  (core func $close (canon stream.drop-readable $bytes))
  (core func $read (canon stream.read $bytes (memory $m)))
  (core module $g
    (import "" "m" (memory 1))
    (import "" "new" (func $new (result i64)))
    (import "" "write" (func $write (param i32 i32 i32) (result i32)))
    (import "" "cancel" (func $cancel (param i32) (result i32)))
    (import "" "end" (func $end (param i32)))
    (import "" "close" (func $close (param i32)))
    (import "" "read" (func $read (param i32 i32 i32) (result i32)))
    (global $writer (mut i32) (i32.const 0))
    (global $unused (mut i32) (i32.const 0))
    (data (i32.const 0) "abc")
    (func (export "init") (result i32) (local $ends i64)
      call $new local.tee $ends i32.wrap_i64 global.set $unused
      local.get $ends i64.const 32 i64.shr_u i32.wrap_i64 call $end
      call $new local.tee $ends i64.const 32 i64.shr_u i32.wrap_i64 global.set $writer
      global.get $writer i32.const 0 i32.const 3 call $write
      i32.const -1 i32.ne if unreachable end
      local.get $ends i32.wrap_i64)
    (func (export "finish") (result i32) (local $result i32)
      global.get $unused i32.const 8 i32.const 1 call $read
      i32.const 1 i32.ne if unreachable end
      global.get $unused call $close
      global.get $writer call $cancel local.set $result
      global.get $writer call $end local.get $result))
  (core instance $i (instantiate $g (with "" (instance
    (export "m" (memory $m)) (export "new" (func $new)) (export "write" (func $write))
    (export "cancel" (func $cancel)) (export "end" (func $end))
    (export "close" (func $close)) (export "read" (func $read))))))
  (func $init (result $bytes) (canon lift (core func $i "init")))
  (func (export "finish") (result u32) (canon lift (core func $i "finish")))
  (start $init (result (value $reader)))
  (export "bytes" (value $reader)))
