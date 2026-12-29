(component
  (core func $cancel (canon subtask.cancel async))
  (core module $m (import "" "cancel" (func (param i32))))
  (core instance (instantiate $m (with "" (instance (export "cancel" (func $cancel)))))))
