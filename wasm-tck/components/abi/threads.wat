(component
  (core type $start (func (param i32)))
  (core func $id (canon thread.index))
  (core func $get (canon context.get i32 0))
  (core func $set (canon context.set i32 0))
  (core func $get1 (canon context.get i32 1))
  (core func $set1 (canon context.set i32 1))
  (core func $resume (canon thread.resume-later))
  (core func $suspend (canon thread.suspend))
  (core func $yield (canon thread.yield))
  (core func $sr (canon thread.suspend-then-resume))
  (core func $yr (canon thread.yield-then-resume))
  (core func $sp (canon thread.suspend-then-promote))
  (core func $yp (canon thread.yield-then-promote))
  (core instance $ops
    (export "id" (func $id)) (export "get" (func $get)) (export "set" (func $set))
    (export "get1" (func $get1)) (export "set1" (func $set1))
    (export "resume" (func $resume)) (export "suspend" (func $suspend)) (export "yield" (func $yield))
    (export "sr" (func $sr)) (export "yr" (func $yr)) (export "sp" (func $sp)) (export "yp" (func $yp)))
  (core module $worker
    (import "t" "id" (func $id (result i32)))
    (import "t" "get" (func $get (result i32)))
    (import "t" "get1" (func $get1 (result i32)))
    (import "t" "set" (func $set (param i32)))
    (import "t" "set1" (func $set1 (param i32)))
    (import "t" "yr" (func $yr (param i32) (result i32)))
    (import "t" "sr" (func $sr (param i32) (result i32)))
    (import "t" "suspend" (func $suspend (result i32)))
    (import "t" "yield" (func $yield (result i32)))
    (table (export "table") 2 funcref)
    (elem (i32.const 0) $child)
    (global $n (mut i32) (i32.const 0))
    (func (export "sum") (result i32) global.get $n)
    (func $child (param $main i32)
      call $get call $get1 i32.or if unreachable end
      call $id local.get $main i32.eq if unreachable end
      i32.const 20 call $set i32.const 22 call $set1
      local.get $main call $yr drop
      local.get $main call $sr drop
      call $suspend drop
      call $yield drop
      call $get call $get1 i32.add global.set $n))
  (core instance $w (instantiate $worker (with "t" (instance $ops))))
  (alias core export $w "table" (core table $table))
  (core func $new (canon thread.new-indirect $start $table))
  (core module $main
    (import "t" "id" (func $id (result i32)))
    (import "t" "get" (func $get (result i32)))
    (import "t" "get1" (func $get1 (result i32)))
    (import "t" "set" (func $set (param i32)))
    (import "t" "set1" (func $set1 (param i32)))
    (import "t" "resume" (func $resume (param i32)))
    (import "t" "sr" (func $sr (param i32) (result i32)))
    (import "t" "yr" (func $yr (param i32) (result i32)))
    (import "t" "sp" (func $sp (param i32) (result i32)))
    (import "t" "yp" (func $yp (param i32) (result i32)))
    (import "t" "yield" (func $yield (result i32)))
    (import "t" "suspend" (func $suspend (result i32)))
    (import "spawn" "new" (func $new (param i32 i32) (result i32)))
    (import "w" "sum" (func $sum (result i32)))
    (func (export "blocked") (result i32) call $suspend)
    (func (export "run") (param $slot i32) (result i32) (local $child i32)
      i32.const 7 call $set i32.const 11 call $set1
      local.get $slot call $id call $new local.set $child
      local.get $child call $sr drop
      local.get $child call $sp drop
      local.get $child call $resume
      local.get $child call $yp drop
      local.get $child call $yr drop
      call $yield drop
      call $get i32.const 7 i32.ne if unreachable end
      call $get1 i32.const 11 i32.ne if unreachable end
      call $sum))
  (core instance $i (instantiate $main
    (with "t" (instance $ops)) (with "w" (instance $w))
    (with "spawn" (instance (export "new" (func $new))))))
  (func (export "run") (param "slot" u32) (result u32) (canon lift (core func $i "run")))
  (func (export "blocked") (result u32) (canon lift (core func $i "blocked"))))
