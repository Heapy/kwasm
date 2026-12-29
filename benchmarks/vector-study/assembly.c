// Expose the same entry points and compiler inputs as the study's Kotlin/Native executable.
#include "kernels.h"
#include "kwasm_vector.h"

void mix(int isa, int op, signed char *p) {
    kwasm_aot(isa, op, p, 0, 32768, 65536);
}

int copy(signed char *p) {
    return kwasm_transfer(p, 32768, 0, 65536, 0, 0, NULL);
}

int main(void) {
    return kwasm_source(stdout, 0, 32768, 65536, '+') < 0;
}
