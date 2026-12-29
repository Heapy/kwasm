(component
  (import "token" (type $t (sub resource)))
  (import "issue" (func $issue (result (own $t))))
  (start $issue (result (value $v)))
  (export "ticket" (value $v))
  (core module $failing (func $trap unreachable) (start $trap))
  (core instance (instantiate $failing)))
