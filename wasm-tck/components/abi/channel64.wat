(component
 (core module $mem (memory (export "m") i64 65538))
 (core instance $i (instantiate $mem))
 (alias core export $i "m" (core memory $m))
 (type $t (stream u8))
 (type $u (future u8))
 (core func $read (canon stream.read $t async (memory $m)))
 (core func $write (canon future.write $u async (memory $m)))
 (core func $wait (canon waitable-set.wait (memory $m)))
 (core module $probe
   (import "c" "read" (func (param i32 i64 i64) (result i64)))
   (import "c" "write" (func (param i32 i64) (result i32)))
   (import "c" "wait" (func (param i32 i64) (result i32))))
 (core instance (instantiate $probe
   (with "c" (instance (export "read" (func $read)) (export "write" (func $write)) (export "wait" (func $wait)))))))
