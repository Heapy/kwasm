/* Desktop experiment. Only prelinked stencils and code emitted by NativeGenerator are accepted. */
#include "bridge.h"
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#if defined(__APPLE__)
#include <TargetConditionals.h>
#if TARGET_OS_IPHONE
#error JIT is unavailable on iOS
#endif
#include <crt_externs.h>
#include <libkern/OSCacheControl.h>
#else
extern char **environ;
#endif

extern const uint8_t kw_mix[], kw_mix_end[], kw_filter[], kw_filter_end[], kw_alias[], kw_alias_end[];

int kw_code_bytes(void *handle) {
    return ((struct kw_image *)handle)->bytes;
}

void kw_release(void *handle) {
    struct kw_image *image = handle;
    if (image->library) dlclose(image->library);
    if (image->mapping) munmap(image->mapping, (size_t)image->bytes);
    free(image);
}

void *kw_patch(int kind, int multiplier) {
    const uint8_t *start, *end;
    switch (kind) {
        case 0: start = kw_mix; end = kw_mix_end; break;
        case 1: start = kw_filter; end = kw_filter_end; break;
        case 2: start = kw_alias; end = kw_alias_end; break;
        default: return NULL;
    }
    const long page = sysconf(_SC_PAGESIZE);
    const size_t size = (uintptr_t)end - (uintptr_t)start;
    if (page <= 0 || page > INT_MAX || size < 4 || size > (size_t)page) return NULL;
    uint8_t *copy = mmap(NULL, (size_t)page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
    if (copy == MAP_FAILED) return NULL;
    memcpy(copy, start, size);
    if (kind != 2) {
        // A single, aligned little-endian data word follows the return. Never rewrite an opcode.
        uint32_t value = (uint32_t)multiplier;
        memcpy(copy + size - 4, &value, 4);
    }
    struct kw_image *image = malloc(sizeof(*image));
    if (!image || mprotect(copy, (size_t)page, PROT_READ | PROT_EXEC)) {
        munmap(copy, (size_t)page);
        free(image);
        return NULL;
    }
#if defined(__APPLE__)
    sys_icache_invalidate(copy, size);
#else
    __builtin___clear_cache((char *)copy, (char *)copy + size);
#endif
    *image = (struct kw_image){(kw_entry *)copy, copy, NULL, (int)page};
    return image;
}

static int wait_compiler(pid_t pid) {
    // Only the child we just spawned is subject to this deadline.
    for (int attempt = 0; attempt < 5000; attempt++) {
        int status = 0;
        pid_t child = waitpid(pid, &status, WNOHANG);
        if (child == pid) return WIFEXITED(status) && WEXITSTATUS(status) == 0;
        if (child < 0 && errno != EINTR) return 0;
        struct timespec delay = {0, 1000000};
        nanosleep(&delay, NULL);
    }
    kill(pid, SIGKILL);
    while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {}
    return 0;
}

void *kw_clang(const char *source) {
    if (!source || access("/usr/bin/clang", X_OK)) return NULL;
    char dir[] = "/tmp/kwasm-loop-XXXXXX";
    if (!mkdtemp(dir)) return NULL;
    char input[sizeof(dir) + 16], output[sizeof(dir) + 16];
    snprintf(input, sizeof(input), "%s/loop.c", dir);
    snprintf(output, sizeof(output), "%s/loop.so", dir);
    struct kw_image *image = NULL;
    void *lib = NULL;
    FILE *f = fopen(input, "wx");
    if (!f) goto finish;
    int ok = fputs(source, f);
    if (fclose(f) || ok < 0) goto finish;
#if defined(__APPLE__)
    char **env = *_NSGetEnviron();
    char *link = "-dynamiclib";
#else
    char **env = environ;
    char *link = "-shared";
#endif
    char *args[] = {"/usr/bin/clang", "-O3", "-ffreestanding", "-fPIC", link, input, "-o", output, NULL};
    pid_t pid;
    if (posix_spawn(&pid, args[0], NULL, NULL, args, env) || !wait_compiler(pid)) goto finish;
    struct stat stats;
    if (stat(output, &stats) || stats.st_size <= 0 || stats.st_size > INT_MAX) goto finish;
    lib = dlopen(output, RTLD_NOW | RTLD_LOCAL);
    if (!lib) goto finish;
    void *entry = dlsym(lib, "kwasm_kernel");
    if (!entry) goto finish;
    image = malloc(sizeof(*image));
    if (image) *image = (struct kw_image){(kw_entry *)entry, NULL, lib, (int)stats.st_size};
finish:
    if (!image && lib) dlclose(lib);
    unlink(input);
    unlink(output);
    rmdir(dir);
    return image;
}
