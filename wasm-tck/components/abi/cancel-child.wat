(component
  (component $callee
    (core func $pressure (canon backpressure.inc))
    (core func $cancel (canon task.cancel))
    (core func $new (canon waitable-set.new))
    (core func $drop (canon waitable-set.drop))
    (core module $m
      (import "" "pressure" (func $pressure))
      (import "" "cancel" (func $cancel))
      (import "" "new" (func $new (result i32)))
      (import "" "drop" (func $drop (param i32)))
      (global $set (mut i32) i32.const 0)
      (func (export "block") call $pressure)
      (func (export "start") (result i32)
        call $new global.set $set
        global.get $set i32.const 4 i32.shl i32.const 2 i32.or)
      (func (export "cb") (param i32 i32 i32) (result i32)
        local.get 0 i32.const 6 i32.ne if unreachable end
        global.get $set call $drop call $cancel i32.const 0))
    (core instance $i (instantiate $m (with "" (instance
      (export "pressure" (func $pressure)) (export "cancel" (func $cancel))
      (export "new" (func $new)) (export "drop" (func $drop))))))
    (func (export "block") (canon lift (core func $i "block")))
    (func (export "start") async
      (canon lift (core func $i "start") async (callback (core func $i "cb")))))
  (instance $callee (instantiate $callee))
  (core func $block (canon lower (func $callee "block")))
  (core func $start (canon lower (func $callee "start") async))
  (core func $cancel (canon subtask.cancel))
  (core func $drop (canon subtask.drop))
  (core module $caller
    (import "" "block" (func $block))
    (import "" "start" (func $start (result i32)))
    (import "" "cancel" (func $cancel (param i32) (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (func (export "run") (param $early i32) (result i32) (local $sub i32)
      local.get $early if call $block end
      call $start i32.const 4 i32.shr_u local.tee $sub
      call $cancel local.get $sub call $drop))
  (core instance $i (instantiate $caller (with "" (instance
    (export "block" (func $block)) (export "start" (func $start))
    (export "cancel" (func $cancel)) (export "drop" (func $drop))))))
  (func (export "run") (param "early" bool) (result u32) (canon lift (core func $i "run"))))
