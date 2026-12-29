(component
  (import "token" (type $token (sub resource)))
  (import "issue" (func $issue (result (own $token))))
  (import "hold" (func $hold async (param "value" (borrow $token))))
  (core func $issue (canon lower (func $issue)))
  (core func $hold (canon lower (func $hold) async))
  (core func $close (canon resource.drop $token))
  (core func $later (canon thread.resume-later))
  (core func $yield (canon thread.yield))
  (core func $suspend (canon thread.suspend))
  (core type $ft (func (param i32)))
  (core module $worker
    (import "" "hold" (func $hold (param i32) (result i32)))
    (import "" "suspend" (func $suspend (result i32)))
    (table (export "t") 1 funcref)
    (elem (i32.const 0) $child)
    (func $child (param i32)
      local.get 0 call $hold i32.const 15 i32.and i32.const 1 i32.ne if unreachable end
      call $suspend drop unreachable))
  (core instance $w (instantiate $worker (with "" (instance
    (export "hold" (func $hold)) (export "suspend" (func $suspend))))))
  (alias core export $w "t" (core table $t))
  (core func $new (canon thread.new-indirect $ft $t))
  (core module $main
    (import "" "new" (func $new (param i32 i32) (result i32)))
    (import "" "later" (func $later (param i32)))
    (import "" "yield" (func $yield (result i32)))
    (import "" "suspend" (func $suspend (result i32)))
    (import "" "issue" (func $issue (result i32)))
    (import "" "close" (func $close (param i32)))
    (func (export "run") (param $action i32) (local $token i32)
      call $issue local.set $token
      i32.const 0 local.get $token call $new call $later
      i32.const 0 local.get $token call $new call $later
      call $yield drop
      local.get $action i32.const 1 i32.eq if local.get $token call $close end
      local.get $action i32.const 2 i32.eq if call $issue drop end
      call $suspend drop unreachable))
  (core instance $m (instantiate $main (with "" (instance
    (export "new" (func $new)) (export "later" (func $later))
    (export "yield" (func $yield)) (export "suspend" (func $suspend))
    (export "issue" (func $issue)) (export "close" (func $close))))))
  (func (export "run") async (param "action" u32) (canon lift (core func $m "run") async)))
