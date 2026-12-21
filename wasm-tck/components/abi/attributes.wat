(component
  (import "primary" (implements "test:data/source@0.3.0") (external-id "source 1") (instance $source
    (export "read" (func (result u32)))))
  (alias export $source "read" (func $read))
  (core func $r (canon lower (func $read)))
  (func $forward (result u32) (canon lift (core func $r)))
  (instance $api (export "read" (func $forward)))
  (export "secondary" (implements "test:data/source@0.3.0") (external-id "sink 2") (instance $api)))
