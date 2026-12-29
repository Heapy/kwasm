#ifndef KWASM_STUDY_KERNELS_H
#define KWASM_STUDY_KERNELS_H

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
