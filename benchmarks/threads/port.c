/* CoreMark port for comparing host execution modes. No in-guest timing or score. */
#include "coremark.h"

#define STACK_BYTES 16384

typedef struct {
    unsigned char *stack_top;
    core_results *results;
    int status;
    int tid;
    unsigned char stack[STACK_BYTES] __attribute__((aligned(16)));
} Worker;

static Worker workers[MULTITHREAD];
static unsigned dispatched;
static unsigned joined;
static unsigned checksum;

ee_u32 default_num_contexts = MULTITHREAD;
volatile ee_s32 seed1_volatile, seed2_volatile, seed5_volatile;
volatile ee_s32 seed3_volatile = 0x66;
volatile ee_s32 seed4_volatile = 1;

__attribute__((import_module("wasi"), import_name("thread-spawn")))
int spawn(Worker *worker);

void start_time(void) {}
void stop_time(void) {}
CORE_TICKS get_time(void) { return 0; }
secs_ret time_in_secs(CORE_TICKS ticks) { return 0; }
void portable_init(core_portable *port, int *argc, char *argv[]) { port->portable_id = 1; }
void portable_fini(core_portable *port) { port->portable_id = 0; }
int ee_printf(const char *format, ...) { return 0; }

ee_u8 core_start_parallel(core_results *results) {
    Worker *worker = &workers[dispatched++];
    worker->stack_top = &worker->stack[STACK_BYTES];
    worker->results = results;
    worker->tid = 0;
    __atomic_store_n(&worker->status, 0, __ATOMIC_SEQ_CST);
    if (spawn(worker) <= 0) __builtin_trap();
    return 0;
}

void compute(int tid, Worker *worker) {
    if (tid <= 0 || tid >= (1 << 29)) __builtin_trap();
    worker->tid = tid;
    iterate(worker->results);
    __atomic_store_n(&worker->status, 1, __ATOMIC_SEQ_CST);
    __builtin_wasm_memory_atomic_notify(&worker->status, 1);
}

ee_u8 core_stop_parallel(core_results *results) {
    Worker *worker = &workers[joined++];
    while (!__atomic_load_n(&worker->status, __ATOMIC_SEQ_CST))
        __builtin_wasm_memory_atomic_wait32(&worker->status, 0, -1LL);
    if (worker->tid <= 0 || worker->results != results ||
        results->crclist != 0xe714 || results->crcmatrix != 0x1fd7 ||
        results->crcstate != 0x8e3a) __builtin_trap();
    for (unsigned i = 0; i + 1 < joined; ++i)
        if (worker->tid == workers[i].tid) __builtin_trap();
    checksum = checksum * 31 + results->crc;
    return 0;
}

extern int core_main(void);

__attribute__((export_name("run")))
unsigned run(unsigned count, unsigned iterations) {
    if (!count || count > MULTITHREAD || !iterations) __builtin_trap();
    default_num_contexts = count;
    seed4_volatile = iterations;
    dispatched = joined = checksum = 0;
    if (core_main() || dispatched != count || joined != count) __builtin_trap();
    return checksum;
}
