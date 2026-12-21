(component
  (import "tick" (func $tick))
  (core func $call (canon lower (func $tick)))
  (core module $module
    (import "" "call" (func $init))
    (start $init))
  (core instance $i (instantiate $module (with "" (instance (export "call" (func $call))))))
  (type $environment (instance (export "get-arguments" (func (result (list string))))))
  (import "wasi:cli/environment@0.2.4" (instance (type $environment)))
  (import "wasi:cli/environment@0.3.0" (instance (type $environment))))
