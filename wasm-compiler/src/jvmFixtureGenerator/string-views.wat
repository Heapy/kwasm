(module
  (type $chars (array (mut i16)))
  (type $get (func (param (ref null any) i32) (result i32)))
  (type $methods (struct (field (ref $get))))
  (type $dispatch (struct (field (ref null any))))
  (type $vtable (struct (field (ref $dispatch))))
  (type $base (sub (struct (field (ref $vtable)))))
  (type $flat (sub final $base (struct (field (ref $vtable)) (field (ref $chars)))))
  (type $slice (sub final $base (struct (field (ref $vtable)) (field (ref $chars)) (field i32))))
  (type $bytes (array i8))
  (type $view (struct (field (ref $bytes)) (field i32) (field (ref null $bytes))))
  (type $packed (struct (field (mut i8)) (field i16)))
  (type $link (struct (field (mut (ref null $link))) (field i32)))
  (type $width (func (param (ref null any)) (result i32)))
  (type $load (func (param i32 (ref $view)) (result i32)))
  (global $effects (mut i32) (i32.const 0))
  (elem declare func $getFlat $getSlice $width $read)
  (func $getFlat (type $get) (param (ref null any) i32) (result i32)
    local.get 0 ref.cast (ref $flat) struct.get $flat 1 local.get 1 array.get_u $chars)
  (func $getSlice (type $get) (param (ref null any) i32) (result i32)
    local.get 0 ref.cast (ref $slice) struct.get $slice 1
    local.get 0 ref.cast (ref $slice) struct.get $slice 2 local.get 1 i32.add array.get_u $chars)
  (func $make (param i32 i32) (result (ref $base))
    local.get 0 if (result (ref $base))
      ref.func $getSlice struct.new $methods struct.new $dispatch struct.new $vtable
      i32.const 0 local.get 1 i32.const 98 i32.const 55357 i32.const 65535 array.new_fixed $chars 5
      i32.const 1 struct.new $slice
    else
      ref.func $getFlat struct.new $methods struct.new $dispatch struct.new $vtable
      local.get 1 i32.const 98 i32.const 55357 i32.const 65535 array.new_fixed $chars 4
      struct.new $flat
    end)
  (func $matches (param (ref null $base) (ref null $base) i32) (result i32) (local i32)
    local.get 2 if
      loop
        block
          block
            local.get 0 local.get 3
            local.get 0 struct.get $base 0 struct.get $vtable 0 struct.get $dispatch 0
            ref.cast (ref $methods) struct.get $methods 0 call_ref $get
            local.get 1 local.get 3
            local.get 1 struct.get $base 0 struct.get $vtable 0 struct.get $dispatch 0
            ref.cast (ref $methods) struct.get $methods 0 call_ref $get
            i32.ne if i32.const 0 return end
          end
        end
        local.get 3 i32.const 1 i32.add local.tee 3 local.get 2 i32.lt_u br_if 0
      end
    end
    i32.const 1)
  (func (export "compare") (param i32 i32 i32 i32) (result i32)
    local.get 0 i32.const 97 call $make
    local.get 1 local.get 2 call $make
    local.get 3 call $matches)
  (func (export "capacity") (param i32) (result i32) (local (ref null $base))
    local.get 0 i32.const 97 call $make local.tee 1 ref.test (ref $flat)
    if (result i32)
      local.get 1 ref.cast (ref $flat) struct.get $flat 1 array.len
    else
      local.get 1 ref.cast (ref $slice) struct.get $slice 1 array.len
    end)
  (func (export "badCast") (result i32)
    i32.const 1 i32.const 97 call $make i32.const 0 call $getFlat)
  (func (export "null") (result i32)
    ref.null $flat struct.get $flat 1 array.len)
  (func $guard (param i32 i32)
    local.get 0 local.get 1 i32.ge_u if
      i32.const 1 global.set $effects
    end)
  (func $data (param (ref $view)) (result (ref $bytes))
    local.get 0 struct.get $view 2 ref.is_null i32.eqz if
      global.get $effects i32.const 2 i32.add global.set $effects
    end
    local.get 0 struct.get $view 0)
  (func $read (type $load) (param i32 (ref $view)) (result i32)
    local.get 0 local.get 1 struct.get $view 1 call $guard
    local.get 1 call $data local.get 0 array.get_s $bytes)
  (func (export "guarded") (param i32 i32 i32) (result i32 i32) (local (ref $bytes))
    i32.const 127 i32.const 255 array.new_fixed $bytes 2 local.set 3
    local.get 0 local.get 3 local.get 1
    local.get 2 if (result (ref null $bytes)) local.get 3 else ref.null $bytes end
    struct.new $view call $read global.get $effects)
  (func (export "make") (param i32 i32) (result (ref $base))
    local.get 0 local.get 1 call $make)
  (func (export "apply") (param (ref null any) i32 (ref null $get)) (result i32 i32)
    i32.const 77 local.get 0 local.get 1 local.get 2 call_ref $get)
  (func (export "rotate") (param (ref null $base) (ref null $base)) (result i32)
    (local $p (ref null $base)) (local $i i32) (local $sum i32)
    local.get 0 local.set $p
    loop
      local.get $sum
      local.get $p i32.const 0
      local.get $p struct.get $base 0 struct.get $vtable 0 struct.get $dispatch 0
      ref.cast (ref $methods) struct.get $methods 0 call_ref $get
      i32.add local.set $sum
      local.get 1 local.set $p
      local.get $i i32.const 1 i32.add local.tee $i i32.const 3 i32.lt_u br_if 0
    end
    local.get $sum)
  (func $packedRead (param (ref null $packed)) (result i32 i32 i32 i32)
    local.get 0 struct.get_s $packed 0 local.get 0 struct.get_u $packed 0
    local.get 0 struct.get_s $packed 1 local.get 0 struct.get_u $packed 1)
  (func (export "packed") (result i32 i32 i32 i32)
    i32.const 255 i32.const 32769 struct.new $packed call $packedRead)
  (func (export "nils") (result i32 i32 i32)
    ref.null $flat ref.is_null
    ref.null $slice ref.test (ref null $flat)
    ref.null $flat ref.cast (ref null $base) ref.test (ref $base))
  (func $walk (param (ref $link) i32) (result (ref null $link) (ref null $link) i32)
    (local (ref null $link))
    local.get 0 local.set 2
    loop
      local.get 2 struct.get $link 0 local.set 2
      local.get 1 i32.const 1 i32.sub local.tee 1 br_if 0
    end
    local.get 2 local.get 0 local.get 2 struct.get $link 1)
  (func (export "ring") (param i32) (result i32 i32) (local (ref $link)) (local i32)
    ref.null $link i32.const 123 struct.new $link local.set 1
    local.get 1 local.get 1 struct.set $link 0
    local.get 1 local.get 0 call $walk
    local.set 2 ref.eq local.get 2)
  (func (export "overlap") (param (ref null $base) (ref null $base) i32) (result (ref null $base) i32)
    block (result (ref null $base) i32)
      local.get 1 local.get 1 local.get 0 local.get 2 br 0
    end)
  (func (export "merge") (param (ref $flat) (ref $slice) i32) (result (ref null $base))
    local.get 2 if (result (ref $base)) local.get 0 else local.get 1 end)
  (func (export "carry") (param (ref $base) i32) (result (ref null $base))
    local.get 0
    loop (param (ref null $base)) (result (ref null $base))
      local.get 1 i32.const 1 i32.sub local.tee 1 br_if 0
    end)
  (func $width (type $width) (param (ref null any)) (result i32) (local (ref null $view))
    local.get 0 ref.cast (ref null $view) local.tee 1 struct.get $view 1 return)
  (func $find (param (ref null any) (ref $width) (ref $load) i32 i32) (result i32) (local i32)
    local.get 3 local.get 0 local.get 1 call_ref $width i32.gt_u
    if i32.const -1 return end
    local.get 3 if
      loop
        local.get 5 local.get 0 ref.cast (ref $view) local.get 2 call_ref $load
        local.get 4 i32.eq if local.get 5 return end
        local.get 5 i32.const 1 i32.add local.tee 5 local.get 3 i32.lt_u br_if 0
      end
    end
    i32.const -2)
  (func (export "find") (param i32 i32 i32) (result i32)
    local.get 0 if (result (ref null any))
      local.get 0 i32.const 1 i32.eq if (result (ref null any))
        ref.null any
      else
        i32.const 0 i32.const 0 struct.new $packed
      end
    else
      i32.const 127 i32.const 255 array.new_fixed $bytes 2
      i32.const 2 ref.null $bytes struct.new $view
    end
    ref.func $width ref.func $read local.get 1 local.get 2 call $find))
