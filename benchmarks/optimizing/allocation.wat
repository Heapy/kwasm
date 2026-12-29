(module
  (type $chars (array i16))
  (type $read (func (param (ref null $chars) i32) (result i32)))
  (elem declare func $get)
  (func $get (type $read)
    local.get 0 local.get 1 array.get_u $chars)
  (func $sum (param (ref null $chars) i32 (ref $read)) (result i32) (local i32)
    loop
      local.get 3 local.get 0 i32.const 0 local.get 2 call_ref $read i32.add local.set 3
      local.get 1 i32.const 1 i32.sub local.tee 1 br_if 0
    end
    local.get 3)
  (func (export "numeric") (param i32) (result i32) (local i32)
    loop
      local.get 1 i32.const 7 i32.add local.set 1
      local.get 0 i32.const 1 i32.sub local.tee 0 br_if 0
    end
    local.get 1)
  (func (export "managed") (param i32) (result i32)
    i32.const 7 array.new_fixed $chars 1 local.get 0 ref.func $get call $sum))
