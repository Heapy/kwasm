#include "kwasm_vector.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

/* Misaligned, loop-carried overlap. A store changes both inputs of the next vector. */
static void check_loop(int isa, int op, int signal) {
    signed char expected[256], actual[256], flag;
    for (int i = 0; i < 256; ++i) expected[i] = (signed char)(i * 73 + 41);
    memcpy(actual, expected, sizeof(actual));
    kwasm_interrupt(&flag, signal > 0);
    int end = signal > 0 ? 16 : 192;
    for (int p = 0; p < end; p += 16) {
        uint32_t x[4], y[4], z[4];
        memcpy(x, expected + p + 1, 16);
        memcpy(y, expected + p + 2, 16);
        for (int i = 0; i < 4; ++i)
            z[i] = op == 0xae ? x[i] + y[i] : op == 0xb1 ? x[i] - y[i] : x[i] * y[i];
        memcpy(expected + p + 9, z, 16);
    }
    assert(kwasm_loop(isa, op, actual, 192, 1, 2, 9, signal < 0 ? NULL : &flag) == end);
    assert(memcmp(expected, actual, sizeof(actual)) == 0);
}

/* Test-only alias: the nth store sets the flag, making the poll deterministic. */
static void check_edge(int isa, int n) {
    signed char data[256] = {0};
    memset(data, 1, 128);
    signed char *flag = data + 128 + (n - 1) * 16;
    assert(kwasm_loop(isa, 0xae, data, 128, 0, 0, 128, flag) == n * 16);
    for (int i = 0; i < 128; ++i) assert(data[128 + i] == (i < n * 16 ? 2 : 0));
}

static void check_transfer(int copy, int n) {
    signed char data[256] = {0};
    memset(data, 1, 128);
    signed char *flag = data + 128 + (n - 1) * 16;
    uint64_t bits[2] = {0x800000007fc01234ULL, 0x7fa00005deadbeefULL};
    assert(kwasm_transfer(data, 128, copy ? 0 : -1, 128, bits[0], bits[1], flag) == n * 16);
    for (int i = 0; i < 128; ++i) {
        signed char expected = copy ? 1 : ((signed char *)bits)[i % 16];
        assert(data[128 + i] == (i < n * 16 ? expected : 0));
    }
}

/* A three-byte shift overlaps both the current load and the following one. */
static void check_forward_copy(void) {
    signed char data[256], expected[256], block[16];
    for (int i = 0; i < 256; ++i) data[i] = (signed char)i;
    memcpy(expected, data, sizeof(data));
    for (int i = 0; i < 128; i += 16) {
        memcpy(block, expected + i + 1, 16);
        memcpy(expected + i + 4, block, 16);
    }
    assert(kwasm_transfer(data, 128, 1, 4, 0, 0, NULL) == 128);
    assert(memcmp(expected, data, sizeof(data)) == 0);
}

int main(void) {
    check_forward_copy();
    for (int n = 1; n <= 8; ++n) {
        check_transfer(0, n);
        check_transfer(1, n);
    }
    int highest = kwasm_max_isa();
    for (int isa = highest == 1 ? 1 : 2; isa <= highest; ++isa) {
        for (int n = 1; n <= 8; ++n) check_edge(isa, n);
        for (int stop = -1; stop <= 1; ++stop) {
            check_loop(isa, 0xae, stop);
            check_loop(isa, 0xb1, stop);
            check_loop(isa, 0xb5, stop);
        }
        printf("loop ISA %d passed\n", isa);
    }
    return 0;
}
