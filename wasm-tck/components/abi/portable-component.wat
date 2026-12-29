(component
  (import "wasi:clocks/monotonic-clock@0.3.3" (instance $clock
    (export "wait-for" (func async (param "how-long" u64)))))
  (import "wasi:cli/stdout@0.3.3" (instance $stdout
    (type $codes (enum "io" "illegal-byte-sequence" "pipe"))
    (export "error-code" (type $error (eq $codes)))
    (export "write-via-stream" (func (param "data" (stream u8)) (result (future (result (error $error))))))))
  (alias export $stdout "error-code" (type $error))
  (type $bytes (stream u8))
  (type $status (future (result (error $error))))
  (core module $storage
    (memory (export "memory") 1)
    (table (export "table") 1 funcref)
    (global $n (export "n") (mut i32) (i32.const 0))
    (func $once
      global.get $n i32.const 1 i32.add global.set $n
      i32.const 0 i32.const 19 i32.store)
    (start $once)
    (func (export "init") (result i32)
      i32.const 0 i32.const 0 i32.load i32.const 1 i32.add i32.store
      i32.const 0 i32.load)
    (func (export "release") (param i32)
      global.get $n local.get 0 i32.add global.set $n))
  (core instance $s (instantiate $storage))
  (alias core export $s "memory" (core memory $m))
  (func $init (result u32) (canon lift (core func $s "init")))
  (start $init (result (value $initial)))
  (export "initial" (value $initial))
  (type $token (resource (rep i32) (dtor (core func $s "release"))))
  (core func $new (canon resource.new $token))
  (core func $drop (canon resource.drop $token))
  (core func $begin (canon lower (func $clock "wait-for") async))
  (core func $join (canon waitable.join))
  (core func $set (canon waitable-set.new))
  (core func $free (canon waitable-set.drop))
  (core func $wait (canon waitable-set.wait (memory $m)))
  (core func $forget (canon subtask.drop))
  (core func $return (canon task.return (result u32)))
  (core func $output (canon lower (func $stdout "write-via-stream")))
  (core func $stream (canon stream.new $bytes))
  (core func $write (canon stream.write $bytes (memory $m) async))
  (core func $close (canon stream.drop-writable $bytes))
  (core func $read (canon future.read $status (memory $m) async))
  (core func $finish (canon future.drop-readable $status))
  (core module $main
    (import "s" "memory" (memory 1))
    (import "s" "table" (table 1 funcref))
    (import "s" "n" (global $n (mut i32)))
    (import "" "return" (func $return (param i32)))
    (import "" "new" (func $new (param i32) (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (import "" "begin" (func $begin (param i64) (result i32)))
    (import "" "join" (func $join (param i32 i32)))
    (import "" "set" (func $set (result i32)))
    (import "" "free" (func $free (param i32)))
    (import "" "wait" (func $wait (param i32 i32) (result i32)))
    (import "" "forget" (func $forget (param i32)))
    (import "" "output" (func $output (param i32) (result i32)))
    (import "" "stream" (func $stream (result i64)))
    (import "" "write" (func $write (param i32 i32 i32) (result i32)))
    (import "" "close" (func $close (param i32)))
    (import "" "read" (func $read (param i32 i32) (result i32)))
    (import "" "finish" (func $finish (param i32)))
    (type $fn (func (result i32)))
    (func $answer (result i32) i32.const 0 i32.load global.get $n i32.add)
    (elem (i32.const 0) $answer)
    (data (i32.const 32) "hello world")
    (func (export "timer") call $timer call $return)
    (func $timer (result i32) (local $token i32) (local $set i32) (local $sub i32)
      i32.const 21 call $new local.set $token
      i64.const 1000 call $begin i32.const 4 i32.shr_u local.tee $sub
      if
        local.get $sub call $set local.tee $set call $join
        local.get $set i32.const 8 call $wait i32.const 1 i32.ne if unreachable end
        i32.const 8 i32.load local.get $sub i32.ne if unreachable end
        local.get $sub call $forget
        local.get $set call $free
      end
      local.get $token call $drop
      i32.const 0 call_indirect (type $fn))
    (func $await (param $id i32) (param $status i32) (result i32) (local $set i32)
      local.get $status i32.const -1 i32.ne if local.get $status return end
      local.get $id call $set local.tee $set call $join
      local.get $set i32.const 8 call $wait drop
      local.get $id i32.const 0 call $join
      local.get $set call $free
      i32.const 12 i32.load)
    (func (export "send") (result i32) (local $pipe i64) (local $future i32) (local $writer i32)
      call $stream local.tee $pipe i32.wrap_i64 call $output local.set $future
      local.get $pipe i64.const 32 i64.shr_u i32.wrap_i64 local.tee $writer
      local.get $writer i32.const 32 i32.const 11 call $write call $await i32.const 176 i32.ne if unreachable end
      local.get $writer call $close
      local.get $future local.get $future i32.const 4 call $read call $await if unreachable end
      i32.const 4 i32.load8_u if unreachable end
      local.get $future call $finish
      i32.const 11))
  (core instance $main (instantiate $main
    (with "s" (instance $s))
    (with "" (instance
      (export "return" (func $return))
      (export "new" (func $new)) (export "drop" (func $drop))
      (export "begin" (func $begin)) (export "join" (func $join)) (export "set" (func $set))
      (export "wait" (func $wait)) (export "free" (func $free)) (export "forget" (func $forget))
      (export "output" (func $output)) (export "stream" (func $stream))
      (export "write" (func $write)) (export "close" (func $close))
      (export "read" (func $read)) (export "finish" (func $finish))))))
  (func (export "timer") async (result u32) (canon lift (core func $main "timer") async))
  (func (export "send") async (result u32) (canon lift (core func $main "send"))))
