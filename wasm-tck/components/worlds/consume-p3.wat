;; Move a response back through the same component. Only bytes flow between guest
;; buffers. Drop both compound futures on the read side before notifying writers.
(module
  (import "wasi:cli/exit@0.3.3" "exit-with-code" (func $exit (param i32)))
  (import "wasi:filesystem/preopens@0.3.3" "get-directories" (func $dirs (param i32)))
  (import "wasi:filesystem/types@0.3.3" "[method]descriptor.symlink-at" (func $link (param i32 i32 i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.3.3" "[method]descriptor.readlink-at" (func $target (param i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.3.3" "[method]descriptor.unlink-file-at" (func $unlink (param i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.3.3" "[resource-drop]descriptor" (func $close (param i32)))
  (import "wasi:http/types@0.3.3" "[constructor]fields" (func $fields (result i32)))
  (import "wasi:http/types@0.3.3" "[static]response.new" (func $response (param i32 i32 i32 i32 i32)))
  (import "wasi:http/types@0.3.3" "[static]response.consume-body" (func $consume (param i32 i32 i32)))
  (import "wasi:http/types@0.3.3" "[stream-new-0][static]response.new" (func $pipe (result i64)))
  (import "wasi:http/types@0.3.3" "[async-lower][stream-write-0][static]response.new" (func $put (param i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.3.3" "[stream-drop-writable-0][static]response.new" (func $close-stream (param i32)))
  (import "wasi:http/types@0.3.3" "[stream-read-0][static]response.new" (func $read (param i32 i32 i32) (result i32)))
  (import "wasi:http/types@0.3.3" "[stream-drop-readable-0][static]response.new" (func $end (param i32)))
  (import "wasi:http/types@0.3.3" "[future-new-1][static]response.new" (func $trailers (result i64)))
  (import "wasi:http/types@0.3.3" "[future-write-1][static]response.new" (func $write (param i32 i32) (result i32)))
  (import "wasi:http/types@0.3.3" "[future-drop-readable-1][static]response.new" (func $read-end (param i32)))
  (import "wasi:http/types@0.3.3" "[future-drop-writable-1][static]response.new" (func $write-end (param i32)))
  (import "wasi:http/types@0.3.3" "[future-new-2][static]response.new" (func $receipt (result i64)))
  (import "wasi:http/types@0.3.3" "[future-write-2][static]response.new" (func $send (param i32 i32) (result i32)))
  (import "wasi:http/types@0.3.3" "[future-drop-readable-2][static]response.new" (func $done (param i32)))
  (import "wasi:http/types@0.3.3" "[future-drop-writable-2][static]response.new" (func $sent (param i32)))
  (import "$root" "[waitable-set-new]" (func $new (result i32)))
  (import "$root" "[waitable-set-drop]" (func $drop (param i32)))
  (import "$root" "[waitable-join]" (func $join (param i32 i32)))
  (import "$root" "[waitable-set-wait]" (func $wait (param i32 i32) (result i32)))
  (memory (export "memory") 1)
  (data (i32.const 320) "a.txt")
  (data (i32.const 328) "alias")
  (global $heap (mut i32) (i32.const 512))
  (func (export "cabi_realloc") (param $ptr i32) (param i32) (param $align i32) (param $size i32) (result i32)
    (local $p i32)
    local.get $ptr if unreachable end
    global.get $heap local.get $align i32.add i32.const 1 i32.sub
    i32.const 0 local.get $align i32.sub i32.and local.tee $p
    local.get $size i32.add global.set $heap
    global.get $heap i32.const 65536 i32.gt_u if unreachable end
    local.get $p)
  (func $check-link (local $dir i32)
    i32.const 0 call $dirs
    i32.const 4 i32.load i32.const 1 i32.ne if unreachable end
    i32.const 0 i32.load i32.load local.set $dir
    local.get $dir i32.const 320 i32.const 5 i32.const 328 i32.const 5 i32.const 0 call $link
    i32.const 0 i32.load8_u if unreachable end
    local.get $dir i32.const 328 i32.const 5 i32.const 0 call $target
    i32.const 0 i32.load8_u if unreachable end
    i32.const 8 i32.load i32.const 5 i32.ne if unreachable end
    i32.const 4 i32.load i32.load i32.const 320 i32.load i32.ne if unreachable end
    i32.const 4 i32.load i32.load8_u offset=4 i32.const 116 i32.ne if unreachable end
    local.get $dir i32.const 328 i32.const 5 i32.const 0 call $unlink
    i32.const 0 i32.load8_u if unreachable end
    local.get $dir call $close)
  (func $writer (param i64) (result i32) local.get 0 i64.const 32 i64.shr_u i32.wrap_i64)
  (func $check-response (local $a i64) (local $b i64) (local $body i64) (local $status i32) (local $set i32)
    call $trailers local.set $a
    call $receipt local.set $b
    call $pipe local.set $body
    call $fields i32.const 1 local.get $body i32.wrap_i64 local.get $a i32.wrap_i64 i32.const 32 call $response
    i32.const 32 i32.load local.get $b i32.wrap_i64 i32.const 40 call $consume
    i32.const 52 i32.const 0x63626100 i32.store
    local.get $body call $writer i32.const 52 i32.const 4 call $put local.set $status
    i32.const 40 i32.load i32.const 56 i32.const 4 call $read i32.const 64 i32.ne if unreachable end
    i32.const 56 i32.load i32.const 0x63626100 i32.ne if unreachable end
    local.get $status i32.const -1 i32.eq if
      local.get $body call $writer call $new local.tee $set call $join
      local.get $set i32.const 256 call $wait i32.const 3 i32.ne if unreachable end
      i32.const 256 i32.load local.get $body call $writer i32.ne if unreachable end
      i32.const 260 i32.load local.set $status
      local.get $body call $writer i32.const 0 call $join local.get $set call $drop
    end
    local.get $status i32.const 64 i32.ne if unreachable end
    local.get $body call $writer call $close-stream
    i32.const 40 i32.load i32.const 56 i32.const 1 call $read i32.const 1 i32.ne if unreachable end
    i32.const 40 i32.load call $end
    i32.const 44 i32.load call $read-end
    i32.const 36 i32.load call $done
    ;; The host can either accept the status or forward the reader drop.
    local.get $a call $writer i32.const 64 call $write i32.const 1 i32.gt_u if unreachable end
    local.get $a call $writer call $write-end
    local.get $b call $writer i32.const 64 call $send i32.const 1 i32.gt_u if unreachable end
    local.get $b call $writer call $sent)
  (func (export "wasi:cli/run@0.3.3#run") (result i32)
    call $check-link call $check-response
    i32.const 7 call $exit unreachable))
