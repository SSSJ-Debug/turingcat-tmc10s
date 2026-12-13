/*
 * shim.c —— 最小运行时（ARM 直接系统调用，不依赖任何 libc）
 *
 * 为什么要这样：安卓 4.4 的 linker 不认 glibc 的版本化符号，
 * 而 -nostdlib 编出来的 .so 如果还引用 open/read/write，
 * 会在 dlopen 时报 "cannot locate symbol"。所以这里全部改成 svc #0。
 */
#include <stddef.h>
#include <stdint.h>
#include <stdarg.h>

/* ---- ARM EABI 系统调用号（32 位）---- */
#define NR_read   3
#define NR_write  4
#define NR_open   5
#define NR_close  6
#define NR_ioctl  54
#define NR_fcntl  55

static inline long sc1(long n, long a) {
    register long r7 __asm__("r7") = n;
    register long r0 __asm__("r0") = a;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r7) : "memory");
    return r0;
}

static inline long sc3(long n, long a, long b, long c) {
    register long r7 __asm__("r7") = n;
    register long r0 __asm__("r0") = a;
    register long r1 __asm__("r1") = b;
    register long r2 __asm__("r2") = c;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r7), "r"(r1), "r"(r2) : "memory");
    return r0;
}

/* ---- 内存操作 ---- */
void *memcpy(void *d, const void *s, size_t n) {
    unsigned char *a = (unsigned char *) d;
    const unsigned char *b = (const unsigned char *) s;
    while (n--) *a++ = *b++;
    return d;
}

void *memset(void *d, int c, size_t n) {
    unsigned char *a = (unsigned char *) d;
    while (n--) *a++ = (unsigned char) c;
    return d;
}

void *memmove(void *d, const void *s, size_t n) {
    unsigned char *a = (unsigned char *) d;
    const unsigned char *b = (const unsigned char *) s;
    if (a < b) { while (n--) *a++ = *b++; }
    else { a += n; b += n; while (n--) *--a = *--b; }
    return d;
}

int memcmp(const void *a, const void *b, size_t n) {
    const unsigned char *x = (const unsigned char *) a;
    const unsigned char *y = (const unsigned char *) b;
    while (n--) { if (*x != *y) return (int) *x - (int) *y; x++; y++; }
    return 0;
}

/* ---- 堆：静态池 + bump（SBC 只在 init 分配一次）---- */
static unsigned char heap[192 * 1024];
static size_t heap_used;

void *malloc(size_t n) {
    n = (n + 15) & ~(size_t) 15;
    if (heap_used + n > sizeof(heap)) return (void *) 0;
    void *p = heap + heap_used;
    heap_used += n;
    return p;
}

void free(void *p) { (void) p; }

void *calloc(size_t a, size_t b) {
    size_t n = a * b;
    void *p = malloc(n);
    if (p) memset(p, 0, n);
    return p;
}

void *realloc(void *p, size_t n) { (void) p; return malloc(n); }

int *__errno_location(void) { static int e; return &e; }

void __assert_fail(const char *a, const char *b, unsigned int c, const char *d) {
    (void) a; (void) b; (void) c; (void) d;
}

/* ---- 文件 / 设备操作（全走系统调用）---- */
int btk_open(const char *path, int flags) {
    long r = sc3(NR_open, (long) path, flags, 0);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return (int) r;
}

long btk_read(int fd, void *buf, size_t n) {
    long r = sc3(NR_read, fd, (long) buf, (long) n);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return r;
}

long btk_write(int fd, const void *buf, size_t n) {
    long r = sc3(NR_write, fd, (long) buf, (long) n);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return r;
}

int btk_close(int fd) {
    long r = sc1(NR_close, fd);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return 0;
}

int btk_fcntl(int fd, int cmd, long arg) {
    long r = sc3(NR_fcntl, fd, cmd, arg);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return (int) r;
}

int btk_ioctl(int fd, unsigned long req, long arg) {
    long r = sc3(NR_ioctl, fd, (long) req, arg);
    if (r < 0) { *__errno_location() = (int) -r; return -1; }
    return (int) r;
}

/* assert 链带上来的符号 */
int raise(int sig) { (void) sig; return 0; }
void abort(void) { for (;;) { } }
