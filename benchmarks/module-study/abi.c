/* Run the same desktop ABI and publication checks on ARM64 and System V x64. */
#include "bridge.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#if defined(__APPLE__)
#include <mach/mach.h>
#include <mach/mach_vm.h>
#endif

static int read_execute_only(const void *p) {
#if defined(__APPLE__)
    mach_vm_address_t at = (mach_vm_address_t)p;
    mach_vm_size_t size;
    vm_region_basic_info_data_64_t info;
    mach_msg_type_number_t count = VM_REGION_BASIC_INFO_COUNT_64;
    mach_port_t object = MACH_PORT_NULL;
    kern_return_t result = mach_vm_region(mach_task_self(), &at, &size, VM_REGION_BASIC_INFO_64,
                                         (vm_region_info_t)&info, &count, &object);
    if (object != MACH_PORT_NULL) mach_port_deallocate(mach_task_self(), object);
    return result == KERN_SUCCESS && at <= (uintptr_t)p &&
           info.protection == (VM_PROT_READ | VM_PROT_EXECUTE);
#else
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[512], access[5];
    int ok = 0;
    while (fgets(line, sizeof(line), f)) {
        unsigned long low, high;
        if (sscanf(line, "%lx-%lx %4s", &low, &high, access) == 3 &&
            low <= (uintptr_t)p && (uintptr_t)p < high) {
            ok = !strncmp(access, "r-x", 3);
            break;
        }
    }
    fclose(f);
    return ok;
#endif
}

static void test_register_alias(void) {
    struct kw_image *alias = kw_patch(2, 0);
    assert(alias && read_execute_only(alias->mapping));
    int64_t slots[2];
    double initial[2] = {0.5, 1.75};
    memcpy(slots, initial, sizeof(slots));
    // Include a NaN payload and the sign bit of minus zero in different halves.
    uint64_t payload[2] = {UINT64_C(0xfff8abcd12345678), UINT64_C(0x8000000000000000)};
    int8_t bytes[34] = {0}, stop = 0;
    memcpy(bytes + 1, payload, 16);
    assert(kw_run(alias, slots, bytes + 1, 1, &stop) == 1);
    double result;
    memcpy(&result, slots, 8);
    assert(result == 2.25 && !memcmp(payload, bytes + 17, 16));
    assert(!bytes[0] && !bytes[33]);
    kw_release(alias);
}

static void test_loop(int kind, int multiplier, int limit, int8_t stop) {
    struct kw_image *image = kw_patch(kind, multiplier);
    assert(image && read_execute_only(image->mapping) && image->bytes > 0);
    int64_t slots[8] = {kind ? 1 : 4096, 42, -7, 0, 0, 1, 2, 3};
    int64_t expected[8];
    memcpy(expected, slots, sizeof(slots));
    static int8_t bytes[65536], reference[65536];
    for (int i = 0; i < 65536; i++) bytes[i] = (int8_t)(i * 3);
    memcpy(reference, bytes, sizeof(bytes));
    int count = stop ? 1 : limit;
    for (int i = 0; i < count; i++) {
        uint32_t n = (uint32_t)expected[0];
        if (kind) {
            uint32_t a;
            uint16_t b;
            memcpy(&a, reference + n, 4);
            memcpy(&b, reference + n + 1, 2);
            uint32_t value = (a + b) ^ ((uint32_t)expected[2] * multiplier);
            memcpy(reference + n + 32768, &value, 4);
            expected[3] = (int32_t)value;
            expected[4] = expected[0] += 4;
        } else {
            uint32_t a = (uint32_t)expected[1], sum = a + n;
            uint32_t rotated = (sum << (n & 31)) | (sum >> ((0u - n) & 31));
            expected[1] = (int32_t)((rotated ^ a) * multiplier);
            expected[2] = --expected[0];
        }
    }
    assert(kw_run(image, slots, bytes, limit, &stop) == count);
    assert(!memcmp(expected, slots, sizeof(slots)) && !memcmp(reference, bytes, sizeof(bytes)));
    kw_release(image);
}

int main(void) {
    assert(!kw_patch(3, 0));
    test_register_alias();
    for (int kind = 0; kind <= 1; kind++) {
        test_loop(kind, -17, 1, 0);
        test_loop(kind, 16777619, 4096, 0);
        test_loop(kind, 1234567, 4096, 1);
        // Repeatedly publish different constants. This also covers instruction cache reuse.
        for (int n = 1; n <= 32; n++) test_loop(kind, 89 * n, 157, 0);
    }
    puts("PASS scalar ABI, FP/SIMD alias, unaligned v128 spill, taken poll, RX publication, literal replacement");
}
