(component
  (core module $mem (memory (export "m") i64 65538))
  (core instance $i (instantiate $mem))
  (alias core export $i "m" (core memory $m))
  (type $s (stream u8))
  (type $f (future u8))
  (core func $read (canon stream.read $s (memory $m)))
  (core func $later (canon stream.read $s async (memory $m)))
  (core func $cancel (canon stream.cancel-read $s async))
  (core func $close (canon stream.drop-readable $s))
  (core func $stream (canon stream.new $s))
  (core func $write (canon stream.write $s (memory $m)))
  (core func $write-later (canon stream.write $s async (memory $m)))
  (core func $cancel-write (canon stream.cancel-write $s async))
  (core func $end (canon stream.drop-writable $s))
  (core func $get (canon future.read $f (memory $m)))
  (core func $wait-future (canon future.read $f async (memory $m)))
  (core func $cancel-future (canon future.cancel-read $f async))
  (core func $close-future (canon future.drop-readable $f))
  (core func $future (canon future.new $f))
  (core func $put (canon future.write $f (memory $m)))
  (core func $put-later (canon future.write $f async (memory $m)))
  (core func $cancel-put (canon future.cancel-write $f async))
  (core func $end-future (canon future.drop-writable $f))
  (core func $set (canon waitable-set.new))
  (core func $join (canon waitable.join))
  (core func $wait (canon waitable-set.wait (memory $m)))
  (core func $drop (canon waitable-set.drop))
  (core module $guest
    (import "" "m" (memory i64 65538))
    (import "" "read" (func $read (param i32 i64 i64) (result i64)))
    (import "" "later" (func $later (param i32 i64 i64) (result i64)))
    (import "" "cancel" (func $cancel (param i32) (result i32)))
    (import "" "close" (func $close (param i32)))
    (import "" "stream" (func $stream (result i64)))
    (import "" "write" (func $write (param i32 i64 i64) (result i64)))
    (import "" "write-later" (func $write-later (param i32 i64 i64) (result i64)))
    (import "" "cancel-write" (func $cancel-write (param i32) (result i32)))
    (import "" "end" (func $end (param i32)))
    (import "" "get" (func $get (param i32 i64) (result i32)))
    (import "" "wait-future" (func $wait-future (param i32 i64) (result i32)))
    (import "" "cancel-future" (func $cancel-future (param i32) (result i32)))
    (import "" "close-future" (func $close-future (param i32)))
    (import "" "future" (func $future (result i64)))
    (import "" "put" (func $put (param i32 i64) (result i32)))
    (import "" "put-later" (func $put-later (param i32 i64) (result i32)))
    (import "" "cancel-put" (func $cancel-put (param i32) (result i32)))
    (import "" "end-future" (func $end-future (param i32)))
    (import "" "set" (func $set (result i32)))
    (import "" "join" (func $join (param i32 i32)))
    (import "" "wait" (func $wait (param i32 i64) (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (func $ack (param $id i32) (param $status i32) (param $code i32) (result i32) (local $set i32)
      local.get $status i32.const -1 i32.ne if local.get $status return end
      local.get $id call $set local.tee $set call $join
      local.get $set i64.const 4294967312 call $wait local.get $code i32.ne if unreachable end
      i64.const 4294967312 i32.load local.get $id i32.ne if unreachable end
      local.get $id i32.const 0 call $join local.get $set call $drop
      i64.const 4294967316 i32.load)
    (func (export "read") (param $r i32) (result i64)
      local.get $r i64.const 4294967296 i64.const 4 call $read
      i64.const 32 i64.shl i64.const 4294967296 i64.load32_u i64.or
      local.get $r call $close)
    (func (export "get") (param $r i32) (result i32)
      local.get $r i64.const 4294967296 call $get if unreachable end
      local.get $r call $close-future
      i64.const 4294967296 i32.load8_u)
    (func (export "cancel") (param $r i32) (result i32)
      local.get $r i64.const 4294967296 i64.const 7 call $later
      i64.const 4294967295 i64.ne if unreachable end
      local.get $r local.get $r call $cancel i32.const 2 call $ack
      local.get $r call $close)
    (func (export "cancel-future") (param $r i32) (result i32)
      local.get $r i64.const 4294967296 call $wait-future
      i32.const -1 i32.ne if unreachable end
      local.get $r local.get $r call $cancel-future i32.const 4 call $ack
      local.get $r call $close-future)
    (func (export "pair") (result i32) (local $r i32) (local $w i32) (local $pair i64)
      call $stream local.tee $pair i32.wrap_i64 local.set $r
      local.get $pair i64.const 32 i64.shr_u i32.wrap_i64 local.set $w
      i64.const 0 i32.const 0x12345678 i32.store
      local.get $r i64.const 4294967296 i64.const 2 call $later drop
      local.get $w i64.const 0 i64.const 4 call $write i64.const 32 i64.ne if unreachable end
      local.get $w i64.const 2 i64.const 2 call $write-later drop
      local.get $w call $cancel-write i32.const 2 i32.ne if unreachable end
      local.get $w call $end
      local.get $r i32.const -1 i32.const 2 call $ack i32.const 33 i32.ne if unreachable end
      local.get $r call $close
      i64.const 4294967296 i32.load16_u)
    (func (export "send") (result i32) (local $r i32) (local $w i32) (local $pair i64)
      call $future local.tee $pair i32.wrap_i64 local.set $r
      local.get $pair i64.const 32 i64.shr_u i32.wrap_i64 local.set $w
      local.get $w i64.const 0 call $put-later drop
      local.get $w call $cancel-put i32.const 2 i32.ne if unreachable end
      i64.const 0 i32.const 42 i32.store8
      local.get $r i64.const 4294967296 call $wait-future drop
      local.get $w i64.const 0 call $put if unreachable end
      local.get $w call $end-future
      local.get $r i32.const -1 i32.const 4 call $ack if unreachable end
      local.get $r call $close-future
      i64.const 4294967296 i32.load8_u))
  (core instance $g (instantiate $guest (with "" (instance
    (export "m" (memory $m))
    (export "read" (func $read))
    (export "later" (func $later))
    (export "cancel" (func $cancel))
    (export "close" (func $close))
    (export "stream" (func $stream))
    (export "write" (func $write))
    (export "write-later" (func $write-later))
    (export "cancel-write" (func $cancel-write))
    (export "end" (func $end))
    (export "get" (func $get))
    (export "wait-future" (func $wait-future))
    (export "cancel-future" (func $cancel-future))
    (export "close-future" (func $close-future))
    (export "future" (func $future))
    (export "put" (func $put))
    (export "put-later" (func $put-later))
    (export "cancel-put" (func $cancel-put))
    (export "end-future" (func $end-future))
    (export "set" (func $set))
    (export "join" (func $join))
    (export "wait" (func $wait))
    (export "drop" (func $drop))))))
  (func (export "read") async (param "value" $s) (result u64) (canon lift (core func $g "read")))
  (func (export "get") async (param "value" $f) (result u32) (canon lift (core func $g "get")))
  (func (export "cancel") async (param "value" $s) (result u32) (canon lift (core func $g "cancel")))
  (func (export "cancel-future") async (param "value" $f) (result u32) (canon lift (core func $g "cancel-future")))
  (func (export "pair") async (result u32) (canon lift (core func $g "pair")))
  (func (export "send") async (result u32) (canon lift (core func $g "send"))))
