(component
  (component $child
    (import "init" (func $init async (param "n" string) (result string)))
    (import "message" (value $message string))
    (start $init (value $message) (result (value $copy)))
    (export "title" (value $copy)))
  (import "init" (func $init async (param "n" string) (result string)))
  (import "source" (value $source string))
  (instance $i (instantiate $child
    (with "init" (func $init)) (with "message" (value $source))))
  (alias export $i "title" (value $name))
  (import "show" (func $show (param "title" string)))
  (start $show (value $name)))
