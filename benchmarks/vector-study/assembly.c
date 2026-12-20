// Expose the same entry points and compiler inputs as the study's Kotlin/Native executable.
#include "kernels.h"

void mix(int isa, int op, signed char *p) {
    kwasm_aot(isa, op, p, 0, 32768, 65536);
}

int main(void) {
    return kwasm_source(stdout, 0, 32768, 65536, '+') < 0;
}
