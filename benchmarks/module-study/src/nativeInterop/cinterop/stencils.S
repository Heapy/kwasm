/* Position-independent leaves for the counted-kernel ABI. No external targets or
 * absolute addresses. Only the aligned multiply literal is changed on publication. */
#if defined(__APPLE__)
#define SYM(name) _##name
#else
#define SYM(name) name
#endif
.text
.p2align 4
.globl SYM(kw_mix)
SYM(kw_mix):
#if defined(__aarch64__)
    ldr w9, [x0]
    ldr w10, [x0, #8]
    ldr w11, 3f
    mov w8, wzr
1:
    add w12, w9, w10
    neg w13, w9
    ror w12, w12, w13
    eor w12, w12, w10
    mul w10, w12, w11
    sub w9, w9, #1
    add w8, w8, #1
    cmp w8, w2
    b.hs 2f
    ldarb w12, [x3]
    cbz w12, 1b
2:
    sxtw x9, w9
    sxtw x10, w10
    stp x9, x10, [x0]
    str x9, [x0, #16]
    mov w0, w8
    ret
#elif defined(__x86_64__)
    movq %rcx, %r11
    movl (%rdi), %ecx
    movl 8(%rdi), %r8d
    xorl %eax, %eax
1:
    leal (%rcx,%r8), %r9d
    roll %cl, %r9d
    xorl %r8d, %r9d
    movl %r9d, %r8d
    imull 3f(%rip), %r8d
    decl %ecx
    incl %eax
    cmpl %edx, %eax
    jae 2f
    cmpb $0, (%r11)
    je 1b
2:
    movslq %ecx, %rcx
    movslq %r8d, %r8
    movq %rcx, (%rdi)
    movq %r8, 8(%rdi)
    movq %rcx, 16(%rdi)
    ret
#else
#error unsupported architecture
#endif
.p2align 2
3:  .long 0
.globl SYM(kw_mix_end)
SYM(kw_mix_end):

.p2align 4
.globl SYM(kw_filter)
SYM(kw_filter):
#if defined(__aarch64__)
    ldr w9, [x0]
    ldr w10, [x0, #16]
    ldr w11, 3f
    mul w10, w10, w11
    mov w8, wzr
1:
    add x13, x1, x9
    ldr w11, [x13]
    ldurh w12, [x13, #1]
    add w11, w11, w12
    eor w11, w11, w10
    add x13, x13, #8, lsl #12
    str w11, [x13]
    add w9, w9, #4
    add w8, w8, #1
    cmp w8, w2
    b.hs 2f
    ldarb w12, [x3]
    cbz w12, 1b
2:
    sxtw x9, w9
    sxtw x11, w11
    str x9, [x0]
    stp x11, x9, [x0, #24]
    mov w0, w8
    ret
#else
    movl (%rdi), %r8d
    movl 16(%rdi), %r9d
    imull 3f(%rip), %r9d
    xorl %eax, %eax
1:
    movl (%rsi,%r8), %r10d
    movzwl 1(%rsi,%r8), %r11d
    addl %r11d, %r10d
    xorl %r9d, %r10d
    movl %r10d, 32768(%rsi,%r8)
    addl $4, %r8d
    incl %eax
    cmpl %edx, %eax
    jae 2f
    cmpb $0, (%rcx)
    je 1b
2:
    movslq %r10d, %r10
    movslq %r8d, %r8
    movq %r8, (%rdi)
    movq %r10, 24(%rdi)
    movq %r8, 32(%rdi)
    ret
#endif
.p2align 2
3:  .long 0
.globl SYM(kw_filter_end)
SYM(kw_filter_end):

/* Deliberately clobber the FP alias after spilling the full vector. */
.p2align 4
.globl SYM(kw_alias)
SYM(kw_alias):
#if defined(__aarch64__)
    ldr q0, [x1]
    str q0, [sp, #-16]!
    ldp d0, d1, [x0]
    fadd d0, d0, d1
    str d0, [x0]
    ldr q0, [sp], #16
    str q0, [x1, #16]
    mov w0, #1
    ret
#else
    subq $16, %rsp
    movdqu (%rsi), %xmm0
    movdqu %xmm0, (%rsp)
    movsd (%rdi), %xmm0
    addsd 8(%rdi), %xmm0
    movsd %xmm0, (%rdi)
    movdqu (%rsp), %xmm0
    movdqu %xmm0, 16(%rsi)
    addq $16, %rsp
    movl $1, %eax
    ret
#endif
.globl SYM(kw_alias_end)
SYM(kw_alias_end):
#if !defined(__APPLE__)
.section .note.GNU-stack,"",@progbits
#endif
