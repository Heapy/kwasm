#ifndef KWASM_STUDY_COMPILE_H
#define KWASM_STUDY_COMPILE_H

#include <dlfcn.h>
#include <errno.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__APPLE__)
#include <crt_externs.h>
#else
extern char **environ;
#endif

typedef struct {
    void *library;
    void (*run)(signed char *);
    long long bytes;
} kwasm_compiled;

static inline int kwasm_has_jit(void) { return access("/usr/bin/clang", X_OK) == 0; }

static inline int kwasm_source(FILE *f, int left, int right, int output, char operation) {
    return fprintf(f,
        "typedef unsigned int V __attribute__((vector_size(16)));\n"
        "void kwasm_leaf(signed char *p) {\n"
        " V x, y, z;\n"
        " __builtin_memcpy(&x, p + %d, 16);\n"
        " __builtin_memcpy(&y, p + %d, 16);\n"
        " z = x %c y;\n"
        " __builtin_memcpy(p + %d, &z, 16);\n"
        "}\n", left, right, operation, output);
}

// Only fixed source templates, numeric constants and the allowlisted operator enter Clang.
// The loader owns the executable mapping. No writable code pages are requested by kwasm.
static inline void *kwasm_compile(int op, int left, int right, int output) {
    char operation;
    switch (op) {
        case 0xae: operation = '+'; break;
        case 0xb1: operation = '-'; break;
        case 0xb5: operation = '*'; break;
        default: return NULL;
    }
    if (left < 0 || right < 0 || output < 0) return NULL;
    char dir[] = "/tmp/kwasm-vector-XXXXXX";
    if (!mkdtemp(dir)) return NULL;
    char source[sizeof(dir) + 16], image[sizeof(dir) + 16];
    snprintf(source, sizeof(source), "%s/leaf.c", dir);
    snprintf(image, sizeof(image), "%s/leaf.so", dir);
    kwasm_compiled *result = NULL;
    void *library = NULL;
    FILE *f = fopen(source, "wx");
    if (!f) goto finish;
    int n = kwasm_source(f, left, right, output, operation);
    if (fclose(f) != 0 || n < 0) goto finish;
#if defined(__APPLE__)
    char **env = *_NSGetEnviron();
    char *link = "-dynamiclib";
#else
    char **env = environ;
    char *link = "-shared";
#endif
    char *args[] = { "/usr/bin/clang", "-O3", "-fPIC", link, source, "-o", image, NULL };
    pid_t pid, child;
    if (posix_spawn(&pid, args[0], NULL, NULL, args, env) != 0) goto finish;
    int status;
    do { child = waitpid(pid, &status, 0); } while (child < 0 && errno == EINTR);
    if (child != pid || !WIFEXITED(status) || WEXITSTATUS(status)) goto finish;
    struct stat info;
    if (stat(image, &info) != 0) goto finish;
    library = dlopen(image, RTLD_NOW | RTLD_LOCAL);
    if (!library) goto finish;
    void *entry = dlsym(library, "kwasm_leaf");
    if (!entry) goto finish;
    result = (kwasm_compiled *)malloc(sizeof(kwasm_compiled));
    if (result) {
        result->bytes = info.st_size;
        result->library = library;
        result->run = (void (*)(signed char *))entry;
    }
finish:
    if (!result && library) dlclose(library);
    unlink(source);
    unlink(image);
    rmdir(dir);
    return result;
}

static inline long long kwasm_code_bytes(void *handle) { return ((kwasm_compiled *)handle)->bytes; }
static inline void kwasm_run(void *handle, signed char *base) { ((kwasm_compiled *)handle)->run(base); }
static inline void kwasm_release(void *handle) {
    dlclose(((kwasm_compiled *)handle)->library);
    free(handle);
}
#endif
