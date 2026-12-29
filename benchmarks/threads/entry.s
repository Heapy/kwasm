# Child instances must not borrow the parent's linear-memory stack.
.globaltype __stack_pointer, i32
.functype compute (i32, i32) -> ()
.section .text.wasi_thread_start,"",@
.globl wasi_thread_start
.type wasi_thread_start,@function
wasi_thread_start:
    .functype wasi_thread_start (i32, i32) -> ()
    local.get 1
    i32.load 0
    global.set __stack_pointer
    local.get 0
    local.get 1
    call compute
    end_function
