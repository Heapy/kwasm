(component
  (import "token" (type $t (sub resource)))
  (import "issue" (func $issue (result (own $t))))
  (core func $new (canon lower (func $issue)))
  (core func $drop (canon resource.drop $t))
  (core module $m
    (import "" "new" (func $new (result i32)))
    (import "" "drop" (func $drop (param i32)))
    (func (export "run") call $new call $drop)
    (func (export "keep") call $new drop))
  (core instance $i (instantiate $m (with "" (instance
    (export "new" (func $new)) (export "drop" (func $drop))))))
  (func (export "run") (canon lift (core func $i "run")))
  (func (export "keep") (canon lift (core func $i "keep"))))
