#ifndef KWASM_STUDY_KERNELS_H
#define KWASM_STUDY_KERNELS_H

#include <stdint.h>

#if defined(__aarch64__)
#include <arm_neon.h>

static inline int kwasm_max_isa(void) { return 1; }

static __attribute__((noinline)) void kwasm_neon(int op, uint8_t *x, uint8_t *y, uint8_t *z) {
    uint32x4_t a = vreinterpretq_u32_u8(vld1q_u8(x));
    uint32x4_t b = vreinterpretq_u32_u8(vld1q_u8(y));
    uint32x4_t r = op == 0xae ? vaddq_u32(a, b) : op == 0xb1 ? vsubq_u32(a, b) : vmulq_u32(a, b);
    vst1q_u8(z, vreinterpretq_u8_u32(r));
}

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
    static __attribute__((noinline, target(isa))) void name(int op, uint8_t *x, uint8_t *y, uint8_t *z) { \
        __m128i a = _mm_loadu_si128((const __m128i *)x); \
        __m128i b = _mm_loadu_si128((const __m128i *)y); \
        __m128i r = op == 0xae ? _mm_add_epi32(a, b) : op == 0xb1 ? _mm_sub_epi32(a, b) : multiply(a, b); \
        _mm_storeu_si128((__m128i *)z, r); \
    }

KWASM_X86_KERNEL(kwasm_sse2, "sse2", kwasm_mul_sse2)
KWASM_X86_KERNEL(kwasm_sse41, "sse4.1", _mm_mullo_epi32)
KWASM_X86_KERNEL(kwasm_avx2, "avx2", _mm_mullo_epi32)
#undef KWASM_X86_KERNEL
#else
#error No study backend for this target
#endif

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

#if defined(__APPLE__)
#include <TargetConditionals.h>
#endif

#if defined(__linux__) || (defined(__APPLE__) && TARGET_OS_OSX)
#include "compile.h"
#else
// The iOS device and simulator use only the precompiled NEON implementation.
static inline int kwasm_has_jit(void) { return 0; }
static inline void *kwasm_compile(int op, int left, int right, int output) { return 0; }
static inline long long kwasm_code_bytes(void *handle) { return 0; }
static inline void kwasm_run(void *handle, signed char *base) { __builtin_trap(); }
static inline void kwasm_release(void *handle) {}
#endif

#endif
