(component
  (import "token" (type $token (sub resource)))
  (import "issue" (func $issue (result (own $token))))
  (import "consume" (func $consume async (param "value" (own $token))))
  (core func $new (canon lower (func $issue)))
  (core func $take (canon lower (func $consume) async))
  (core module $m
    (import "" "new" (func $new (result i32)))
    (import "" "take" (func $take (param i32) (result i32)))
    (func (export "run") (result i32) call $new call $take))
  (core instance $i (instantiate $m (with "" (instance
    (export "new" (func $new)) (export "take" (func $take))))))
  (func (export "run") async (result u32) (canon lift (core func $i "run"))))
