;; Preopen a private copy of fs-tests.dir. Copy three bytes across two file
;; streams after skipping two bytes of a.txt, then verify the renamed file.
(module
  (import "wasi:cli/exit@0.2.12" "exit" (func $exit (param i32)))
  (import "wasi:filesystem/preopens@0.2.12" "get-directories" (func $dirs (param i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.open-at" (func $open (param i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.set-size" (func $resize (param i32 i64 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.stat-at" (func $stat (param i32 i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.set-times" (func $stamp (param i32 i32 i64 i32 i32 i64 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.set-times-at" (func $stamp-at (param i32 i32 i32 i32 i32 i64 i32 i32 i64 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.is-same-object" (func $same (param i32 i32) (result i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.read-via-stream" (func $in (param i32 i64 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.write-via-stream" (func $out (param i32 i64 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.append-via-stream" (func $append (param i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.advise" (func $advise (param i32 i64 i64 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.sync-data" (func $sync-data (param i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.sync" (func $sync (param i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.read" (func $read (param i32 i64 i64 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.symlink-at" (func $link (param i32 i32 i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.readlink-at" (func $target (param i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.unlink-file-at" (func $unlink (param i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[method]descriptor.rename-at" (func $rename (param i32 i32 i32 i32 i32 i32 i32)))
  (import "wasi:filesystem/types@0.2.12" "[resource-drop]descriptor" (func $close-descriptor (param i32)))
  (import "wasi:io/streams@0.2.12" "[method]input-stream.subscribe" (func $input-poll (param i32) (result i32)))
  (import "wasi:io/streams@0.2.12" "[method]input-stream.skip" (func $skip (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[method]input-stream.blocking-skip" (func $blocking-skip (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]input-stream" (func $close-input-stream (param i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.subscribe" (func $output-poll (param i32) (result i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.check-write" (func $permit (param i32 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.write" (func $write (param i32 i32 i32 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.write-zeroes" (func $zeros (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.blocking-write-zeroes-and-flush" (func $add-zero (param i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.flush" (func $flush (param i32 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.blocking-flush" (func $wait (param i32 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.splice" (func $splice (param i32 i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[method]output-stream.blocking-splice" (func $blocking-splice (param i32 i32 i64 i32)))
  (import "wasi:io/streams@0.2.12" "[resource-drop]output-stream" (func $close-output-stream (param i32)))
  (import "wasi:io/poll@0.2.12" "[method]pollable.block" (func $block (param i32)))
  (import "wasi:io/poll@0.2.12" "[resource-drop]pollable" (func $close-pollable (param i32)))

  (memory (export "memory") 1)
  (global $heap (mut i32) (i32.const 1024))
  (func (export "cabi_realloc") (param $ptr i32) (param i32) (param $align i32) (param $size i32) (result i32)
    (local $p i32)
    local.get $ptr if unreachable end
    global.get $heap local.get $align i32.add i32.const 1 i32.sub
    i32.const 0 local.get $align i32.sub i32.and local.tee $p
    local.get $size i32.add global.set $heap
    global.get $heap i32.const 65536 i32.gt_u if unreachable end
    local.get $p)
  (data (i32.const 128) "a.txt")
  (data (i32.const 144) "copy")
  (data (i32.const 160) "link")
  (data (i32.const 176) "done")
  (data (i32.const 192) "!")
  (func $ok i32.const 0 i32.load8_u if unreachable end)
  (func $handle (result i32) call $ok i32.const 4 i32.load)
  (func $count (result i64) call $ok i32.const 8 i64.load)
  (func $await (param $poll i32)
    local.get $poll call $block
    local.get $poll call $close-pollable)
  (func (export "wasi:cli/run@0.2.12#run") (result i32)
    (local $dir i32) (local $src i32) (local $dst i32) (local $file i32)
    (local $input i32) (local $output i32) (local $left i64) (local $n i64) (local $p i32)
    i32.const 0 call $dirs
    i32.const 4 i32.load i32.const 1 i32.ne if unreachable end
    i32.const 0 i32.load i32.load local.set $dir
    local.get $dir i32.const 0 i32.const 128 i32.const 5 i32.const 0 i32.const 1 i32.const 0 call $open
    call $handle local.set $src
    local.get $dir i32.const 0 i32.const 144 i32.const 4 i32.const 5 i32.const 3 i32.const 0 call $open
    call $handle local.set $dst
    local.get $src local.get $dst call $same if unreachable end
    local.get $src i64.const 0 i64.const 5 i32.const 1 i32.const 0 call $advise call $ok
    local.get $dst i64.const 0 i32.const 0 call $resize call $ok

    local.get $src i64.const 0 i32.const 0 call $in call $handle local.set $input
    local.get $input call $input-poll call $await
    local.get $input i64.const 1 i32.const 0 call $skip
    call $count local.tee $n i64.const 1 i64.gt_u if unreachable end
    (loop $skip-more
      local.get $input i64.const 2 local.get $n i64.sub i32.const 0 call $blocking-skip
      call $count local.tee $left i64.eqz if unreachable end
      local.get $left local.get $n i64.add local.tee $n i64.const 2 i64.lt_u br_if $skip-more)
    local.get $n i64.const 2 i64.ne if unreachable end

    local.get $dst i64.const 0 i32.const 0 call $out call $handle local.set $output
    local.get $output call $output-poll call $await
    local.get $output i32.const 0 call $permit
    call $count i64.eqz if unreachable end
    local.get $output i32.const 192 i32.const 1 i32.const 0 call $write call $ok
    local.get $output i32.const 0 call $wait call $ok
    local.get $output i32.const 0 call $permit
    call $count i64.eqz if unreachable end
    local.get $output i64.const 1 i32.const 0 call $zeros call $ok
    local.get $output i32.const 0 call $flush call $ok
    local.get $output i32.const 0 call $wait call $ok

    ;; Non-blocking splice may report zero. Finish the same range in either case.
    local.get $output local.get $input i64.const 1 i32.const 0 call $splice
    call $count local.tee $n i64.const 1 i64.gt_u if unreachable end
    i64.const 3 local.get $n i64.sub local.set $left
    (loop $more
      local.get $output local.get $input local.get $left i32.const 0 call $blocking-splice
      call $count local.tee $n i64.eqz if unreachable end
      local.get $n local.get $left i64.gt_u if unreachable end
      local.get $left local.get $n i64.sub local.tee $left i64.eqz i32.eqz br_if $more)
    local.get $output i32.const 0 call $wait call $ok
    local.get $output call $close-output-stream
    local.get $input call $close-input-stream
    local.get $src call $close-descriptor
    local.get $dst i32.const 0 call $append call $handle local.set $output
    local.get $output i64.const 1 i32.const 0 call $add-zero call $ok
    local.get $output call $close-output-stream
    local.get $dst i32.const 0 call $sync-data call $ok
    local.get $dst i32.const 0 i64.const 0 i32.const 0 i32.const 1 i64.const 0 i32.const 0 i32.const 0 call $stamp call $ok
    local.get $dst i32.const 0 call $sync call $ok

    local.get $dir i32.const 144 i32.const 4 i32.const 160 i32.const 4 i32.const 0 call $link call $ok
    local.get $dir i32.const 160 i32.const 4 i32.const 0 call $target call $ok
    i32.const 8 i32.load i32.const 4 i32.ne if unreachable end
    i32.const 4 i32.load i32.load i32.const 144 i32.load i32.ne if unreachable end
    local.get $dir i32.const 160 i32.const 4 i32.const 0 call $unlink call $ok
    local.get $dir i32.const 144 i32.const 4 local.get $dir i32.const 176 i32.const 4 i32.const 0 call $rename call $ok
    local.get $dir i32.const 0 i32.const 176 i32.const 4
    i32.const 1 i64.const 0 i32.const 0 i32.const 0 i64.const 0 i32.const 0 i32.const 0 call $stamp-at call $ok
    local.get $dir i32.const 0 i32.const 176 i32.const 4 i32.const 0 call $stat call $ok
    local.get $dir i32.const 0 i32.const 176 i32.const 4 i32.const 0 i32.const 1 i32.const 0 call $open
    call $handle local.set $file
    local.get $file local.get $dst call $same i32.eqz if unreachable end
    local.get $dst call $close-descriptor
    local.get $file i64.const 8 i64.const 0 i32.const 0 call $read call $ok
    i32.const 8 i32.load i32.const 6 i32.ne if unreachable end
    ;; The destination now contains "!\00st-\00".
    i32.const 4 i32.load local.tee $p i32.load16_u i32.const 33 i32.ne if unreachable end
    local.get $p i32.load offset=2 i32.const 0x002d7473 i32.ne if unreachable end
    local.get $file call $close-descriptor
    local.get $dir i32.const 176 i32.const 4 i32.const 0 call $unlink call $ok
    local.get $dir call $close-descriptor
    i32.const 1 call $exit unreachable))
