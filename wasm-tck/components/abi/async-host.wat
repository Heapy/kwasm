(component
  (import "work" (func $work async (param "x" u32) (result u32)))
  (core module $mem (memory (export "memory") 1))
  (core instance $mem (instantiate $mem))
  (alias core export $mem "memory" (core memory $m))
  (core func $start (canon lower (func $work) (memory $m) async))
  (core func $join (canon waitable.join))
  (core func $set (canon waitable-set.new))
  (core func $drop (canon waitable-set.drop))
  (core func $wait (canon waitable-set.wait (memory $m)))
  (core func $poll (canon waitable-set.poll (memory $m)))
  (core func $forget (canon subtask.drop))
  (core func $cancel (canon subtask.cancel))
  (core func $async-cancel (canon subtask.cancel async))
  (core func $ret (canon task.return (result u32)))
  (core func $abort (canon task.cancel))
  (core func $inc (canon backpressure.inc))
  (core func $dec (canon backpressure.dec))
  (core func $get (canon context.get i32 0))
  (core func $put (canon context.set i32 0))
  (core module $main
    (import "" "mem" (memory 1))
    (import "" "start" (func $start (param i32 i32) (result i32)))
    (import "" "join" (func $join (param i32 i32)))
    (import "" "set" (func $set (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (import "" "wait" (func $wait (param i32 i32) (result i32)))
    (import "" "poll" (func $poll (param i32 i32) (result i32)))
    (import "" "forget" (func $forget (param i32)))
    (import "" "cancel" (func $cancel (param i32) (result i32)))
    (import "" "async-cancel" (func $async-cancel (param i32) (result i32)))
    (import "" "ret" (func $ret (param i32)))
    (import "" "abort" (func $abort))
    (import "" "inc" (func $inc))
    (import "" "dec" (func $dec))
    (import "" "get" (func $get (result i32)))
    (import "" "put" (func $put (param i32)))
    (func $begin (param i32) (result i32) (local $sub i32)
      local.get 0 i32.const 16 call $start i32.const 4 i32.shr_u local.tee $sub
      if
        call $set call $put
        local.get $sub call $get call $join
      end
      local.get $sub)
    (func (export "run") (param i32) (result i32)
      call $inc call $dec
      local.get 0 call $begin
      if (result i32)
        call $get i32.const 4 i32.shl i32.const 2 i32.or
      else
        i32.const 16 i32.load call $ret i32.const 0
      end)
    (func (export "callback") (param i32 i32 i32) (result i32)
      local.get 0 i32.const 6 i32.eq if call $abort i32.const 0 return end
      local.get 0 i32.const 1 i32.ne if unreachable end
      local.get 2 i32.const 2 i32.ne if unreachable end
      local.get 1 call $forget call $get call $drop
      i32.const 16 i32.load call $ret i32.const 0)
    (func (export "stackful") (param i32)
      local.get 0 call $sync call $ret)
    (func $sync (export "sync") (param i32) (result i32) (local $sub i32)
      local.get 0 call $begin local.tee $sub
      if
        call $get i32.const 0 call $poll i32.eqz
        if call $get i32.const 0 call $wait drop end
        i32.const 0 i32.load local.get $sub i32.ne if unreachable end
        local.get $sub call $forget call $get call $drop
      end
      i32.const 16 i32.load)
    (func (export "stop") (param i32) (result i32) (local $sub i32)
      local.get 0 i32.const 16 call $start i32.const 4 i32.shr_u local.tee $sub
      call $cancel local.get $sub call $forget)
    (func (export "stop-later") (param i32) (result i32) (local $sub i32) (local $state i32)
      local.get 0 i32.const 16 call $start i32.const 4 i32.shr_u local.tee $sub
      call $async-cancel local.tee $state i32.const -1 i32.eq
      if
        local.get $sub call $set call $put call $get call $join
        call $get i32.const 0 call $wait i32.const 1 i32.ne if unreachable end
        i32.const 4 i32.load local.set $state
        local.get $sub call $forget call $get call $drop
      else
        local.get $sub call $forget
      end
      local.get $state)
    (func (export "underflow") call $dec)
    (func (export "early") (result i32)
      i32.const 42 call $ret call $set i32.const 4 i32.shl i32.const 2 i32.or)
    (func (export "excess") (result i32)
      i32.const 10 call $ret i32.const 11 call $ret i32.const 0)
    (func (export "cancel") (result i32)
      call $set i32.const 4 i32.shl i32.const 2 i32.or))
  (core instance $i (instantiate $main (with "" (instance
    (export "mem" (memory $m)) (export "start" (func $start))
    (export "join" (func $join)) (export "set" (func $set)) (export "drop" (func $drop))
    (export "wait" (func $wait)) (export "poll" (func $poll)) (export "forget" (func $forget))
    (export "cancel" (func $cancel)) (export "async-cancel" (func $async-cancel)) (export "ret" (func $ret)) (export "abort" (func $abort))
    (export "inc" (func $inc)) (export "dec" (func $dec)) (export "get" (func $get)) (export "put" (func $put))))))
  (alias core export $i "callback" (core func $cb))
  (func (export "invoke") async (param "x" u32) (result u32)
    (canon lift (core func $i "run") async (callback $cb)))
  (func (export "stackful") async (param "x" u32) (result u32)
    (canon lift (core func $i "stackful") async))
  (func (export "sync") async (param "x" u32) (result u32) (canon lift (core func $i "sync")))
  (func (export "stop") async (param "x" u32) (result u32) (canon lift (core func $i "stop")))
  (func (export "stop-later") async (param "x" u32) (result u32) (canon lift (core func $i "stop-later")))
  (func (export "underflow") (canon lift (core func $i "underflow")))
  (func (export "early") async (result u32) (canon lift (core func $i "early") async (callback $cb)))
  (func (export "excess") async (result u32) (canon lift (core func $i "excess") async (callback $cb)))
  (func (export "cancel") async (result u32) (canon lift (core func $i "cancel") async (callback $cb))))
