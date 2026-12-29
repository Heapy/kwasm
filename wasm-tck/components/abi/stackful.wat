(component
  (component $callee
    (core func $id (canon thread.index))
    (core func $suspend (canon thread.suspend))
    (core func $resume (canon thread.resume-later))
    (core func $return (canon task.return))
    (core module $worker
      (import "" "id" (func $id (result i32)))
      (import "" "suspend" (func $suspend (result i32)))
      (import "" "resume" (func $resume (param i32)))
      (import "" "return" (func $return))
      (global $parked (mut i32) i32.const 0)
      (func (export "park") (result i32)
        call $id global.set $parked
        i32.const 42 call $suspend drop)
      (func (export "wake")
        global.get $parked call $resume
        call $return))
    (core instance $w (instantiate $worker (with "" (instance
      (export "id" (func $id)) (export "suspend" (func $suspend))
      (export "resume" (func $resume)) (export "return" (func $return))))))
    (func (export "park") async (result u32) (canon lift (core func $w "park")))
    (func (export "wake") async (canon lift (core func $w "wake") async)))
  (instance $i (instantiate $callee))
  (core module $mem (memory (export "memory") 1))
  (core instance $s (instantiate $mem))
  (alias core export $s "memory" (core memory $m))
  (core func $park (canon lower (func $i "park") async (memory $m)))
  (core func $wake (canon lower (func $i "wake") async))
  (core func $set (canon waitable-set.new))
  (core func $join (canon waitable.join))
  (core func $wait (canon waitable-set.wait (memory $m)))
  (core func $drop (canon waitable-set.drop))
  (core func $forget (canon subtask.drop))
  (core func $ret (canon task.return (result u32)))
  (core module $caller
    (import "" "memory" (memory 1))
    (import "" "park" (func $park (param i32) (result i32)))
    (import "" "wake" (func $wake (result i32)))
    (import "" "set" (func $set (result i32)))
    (import "" "join" (func $join (param i32 i32)))
    (import "" "wait" (func $wait (param i32 i32) (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (import "" "forget" (func $forget (param i32)))
    (import "" "ret" (func $ret (param i32)))
    (func (export "run") (local $sub i32) (local $set i32)
      i32.const 16 call $park i32.const 4 i32.shr_u local.set $sub
      call $wake i32.const 2 i32.ne if unreachable end
      local.get $sub call $set local.tee $set call $join
      local.get $set i32.const 0 call $wait i32.const 1 i32.ne if unreachable end
      i32.const 4 i32.load i32.const 2 i32.ne if unreachable end
      local.get $sub call $forget local.get $set call $drop
      i32.const 16 i32.load call $ret))
  (core instance $main (instantiate $caller (with "" (instance
    (export "memory" (memory $m)) (export "park" (func $park)) (export "wake" (func $wake))
    (export "set" (func $set)) (export "join" (func $join)) (export "wait" (func $wait))
    (export "drop" (func $drop)) (export "forget" (func $forget)) (export "ret" (func $ret))))))
  (func (export "run") async (result u32) (canon lift (core func $main "run") async)))
