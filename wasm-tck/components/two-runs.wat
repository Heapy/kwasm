;; The old entry succeeds. Retrying it would hide the error selected by the host.
(component
  (core module $m
    (func (export "old") (result i32) i32.const 0)
    (func (export "new") (result i32) i32.const 1))
  (core instance $i (instantiate $m))
  (func $old (result (result)) (canon lift (core func $i "old")))
  (func $new async (result (result)) (canon lift (core func $i "new")))
  (instance (export "wasi:cli/run@0.2.12") (export "run" (func $old)))
  (instance (export "wasi:cli/run@0.3.3") (export "run" (func $new))))
