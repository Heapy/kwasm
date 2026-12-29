#ifndef KWASM_MODULE_BRIDGE_H
#define KWASM_MODULE_BRIDGE_H
#include <stdint.h>

typedef uint32_t kw_entry(int64_t *, uint8_t *, uint32_t, const uint8_t *);
struct kw_image {
    kw_entry *entry;
    void *mapping;
    void *library;
    int bytes;
};

static inline void kw_signal(int8_t *flag, int value) {
    __atomic_store_n(flag, (int8_t)value, __ATOMIC_RELEASE);
}

static inline int kw_run(void *handle, int64_t *slots, int8_t *memory, int count, const int8_t *flag) {
    const struct kw_image *image = (const struct kw_image *)handle;
    return (int)image->entry(slots, (uint8_t *)memory, (uint32_t)count, (const uint8_t *)flag);
}

void *kw_static(int index);
void *kw_patch(int kind, int multiplier);
void *kw_clang(const char *source);
int kw_code_bytes(void *handle);
void kw_release(void *handle);
#endif
