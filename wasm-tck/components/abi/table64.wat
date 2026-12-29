(component
  (core func $get (canon context.get i64 1))
  (core func $set (canon context.set i64 1))
  (core func $yield (canon thread.yield))
  (core func $resume (canon thread.resume-later))
  (core instance $ops (export "get" (func $get)) (export "set" (func $set))
    (export "yield" (func $yield)) (export "resume" (func $resume)))
  (core type $ft (func (param i64)))
  (core module $m
    (import "t" "get" (func $get (result i64)))
    (import "t" "set" (func $set (param i64)))
    (import "t" "yield" (func $yield (result i32)))
    (table (export "table") i64 1 funcref)
    (elem (i64.const 0) $child)
    (global $n (mut i64) (i64.const 0))
    (func (export "sum") (result i64) global.get $n)
    (func $child (param i64)
      call $get i64.eqz if else unreachable end
      local.get 0 call $set
      call $yield drop
      call $get global.set $n))
  (core instance $i (instantiate $m (with "t" (instance $ops))))
  (alias core export $i "table" (core table $t))
  (core func $new (canon thread.new-indirect $ft $t))
  (core module $main
    (import "t" "get" (func $get (result i64)))
    (import "t" "set" (func $set (param i64)))
    (import "t" "yield" (func $yield (result i32)))
    (import "t" "resume" (func $resume (param i32)))
    (import "m" "sum" (func $sum (result i64)))
    (import "" "new" (func $new (param i64 i64) (result i32)))
    (func (export "run") (param i64) (result i64)
      i64.const 4294967300 call $set
      local.get 0 i64.const 8589934597 call $new call $resume
      call $yield drop call $yield drop
      call $get call $sum i64.add))
  (core instance $j (instantiate $main
    (with "t" (instance $ops)) (with "m" (instance $i))
    (with "" (instance (export "new" (func $new))))))
  (func (export "run") (param "index" u64) (result u64)
    (canon lift (core func $j "run"))))
