#ifndef KWASM_VECTOR_H
#define KWASM_VECTOR_H

#include <stdint.h>

static inline int kwasm_more(int p, int end, signed char *flag) {
    return p < end && (!flag || !__atomic_load_n(flag, __ATOMIC_ACQUIRE));
}

/* All supported targets are little endian. A negative source means constant fill.
 * Stage exactly one vector so each iteration can see the previous one's writes. */
static __attribute__((noinline)) int kwasm_transfer(signed char *base, int end, int source, int output,
                                                    long long low, long long high, signed char *flag) {
    uint64_t value[2] = {(uint64_t)low, (uint64_t)high};
    int p = 0;
    do {
        if (source >= 0) __builtin_memcpy(value, base + source + p, 16);
        __builtin_memcpy(base + output + p, value, 16);
        p += 16;
    } while (kwasm_more(p, end, flag));
    return p;
}

/* Keep the one-operation control separate. The loop can inline the same
 * step and hoist the invariant opcode test, including on x86 ISA variants. */
#define KWASM_REGION(name, attr) \
    static __attribute__((noinline)) attr void name(int op, uint8_t *x, uint8_t *y, uint8_t *z) { \
        name##_step(op, x, y, z); \
    } \
    static __attribute__((noinline)) attr int name##_loop(int op, uint8_t *x, uint8_t *y, uint8_t *z, \
                                                         int end, signed char *flag) { \
        int p = 0; \
        do { \
            name##_step(op, x + p, y + p, z + p); \
            p += 16; \
        } while (kwasm_more(p, end, flag)); \
        return p; \
    }

#if defined(__aarch64__)
#include <arm_neon.h>

static inline int kwasm_max_isa(void) { return 1; }

static inline void kwasm_neon_step(int op, uint8_t *x, uint8_t *y, uint8_t *z) {
    uint32x4_t a = vreinterpretq_u32_u8(vld1q_u8(x));
    uint32x4_t b = vreinterpretq_u32_u8(vld1q_u8(y));
    uint32x4_t r = op == 0xae ? vaddq_u32(a, b) : op == 0xb1 ? vsubq_u32(a, b) : vmulq_u32(a, b);
    vst1q_u8(z, vreinterpretq_u8_u32(r));
}

KWASM_REGION(kwasm_neon, )

#elif defined(__x86_64__)
#include <immintrin.h>

static inline int kwasm_max_isa(void) {
    if (__builtin_cpu_supports("avx2")) return 4;
    if (__builtin_cpu_supports("sse4.1")) return 3;
    return 2;
}

static inline __m128i kwasm_mul_sse2(__m128i a, __m128i b) {
    __m128i even = _mm_mul_epu32(a, b);
    __m128i odd = _mm_mul_epu32(_mm_srli_si128(a, 4), _mm_srli_si128(b, 4));
    return _mm_unpacklo_epi64(_mm_unpacklo_epi32(even, odd), _mm_unpackhi_epi32(even, odd));
}

#define KWASM_X86_KERNEL(name, isa, multiply) \
    static inline __attribute__((target(isa))) void name##_step(int op, uint8_t *x, uint8_t *y, uint8_t *z) { \
        __m128i a = _mm_loadu_si128((const __m128i *)x); \
        __m128i b = _mm_loadu_si128((const __m128i *)y); \
        __m128i r = op == 0xae ? _mm_add_epi32(a, b) : op == 0xb1 ? _mm_sub_epi32(a, b) : multiply(a, b); \
        _mm_storeu_si128((__m128i *)z, r); \
    } \
    KWASM_REGION(name, __attribute__((target(isa))))

KWASM_X86_KERNEL(kwasm_sse2, "sse2", kwasm_mul_sse2)
KWASM_X86_KERNEL(kwasm_sse41, "sse4.1", _mm_mullo_epi32)
KWASM_X86_KERNEL(kwasm_avx2, "avx2", _mm_mullo_epi32)
#undef KWASM_X86_KERNEL
#else
#error No study backend for this target
#endif

#undef KWASM_REGION

static inline void kwasm_aot(int isa, int op, signed char *base, int left, int right, int output) {
    uint8_t *x = (uint8_t *)base + left, *y = (uint8_t *)base + right, *z = (uint8_t *)base + output;
#if defined(__aarch64__)
    (void)isa;
    kwasm_neon(op, x, y, z);
#else
    if (isa == 4) kwasm_avx2(op, x, y, z);
    else if (isa == 3) kwasm_sse41(op, x, y, z);
    else kwasm_sse2(op, x, y, z);
#endif
}

/* A request following reset is either visible to the initial Kotlin pending
 * check or to the acquire load on a taken edge. False positives are harmless:
 * the register branch always checks the authoritative flags before reentry. */
static inline void kwasm_interrupt(signed char *flag, int value) {
    __atomic_store_n(flag, (signed char)value, __ATOMIC_SEQ_CST);
}

static inline int kwasm_loop(int isa, int op, signed char *base, int end,
                             int left, int right, int output, signed char *flag) {
    uint8_t *x = (uint8_t *)base + left, *y = (uint8_t *)base + right, *z = (uint8_t *)base + output;
#if defined(__aarch64__)
    (void)isa;
    return kwasm_neon_loop(op, x, y, z, end, flag);
#else
    if (isa == 4) return kwasm_avx2_loop(op, x, y, z, end, flag);
    if (isa == 3) return kwasm_sse41_loop(op, x, y, z, end, flag);
    return kwasm_sse2_loop(op, x, y, z, end, flag);
#endif
}

#endif
