/* Freestanding integer benchmark: sieve, matrix multiply and CRC32.
 * It uses only raw Linux write/exit system calls, so it runs under cpucompat,
 * QEMU user mode and a QEMU full-system Linux guest. */
#include <stdint.h>

#if defined(__APPLE__) && defined(__x86_64__)
static long sys_write(long fd, const void *buf, long len) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(0x2000004L), "D"(fd), "S"(buf), "d"(len) : "rcx", "r11", "memory");
    return ret;
}
static void sys_exit(long code) {
    __asm__ volatile("syscall" :: "a"(0x2000001L), "D"(code) : "rcx", "r11", "memory");
    __builtin_unreachable();
}
#elif defined(__x86_64__)
static long sys_write(long fd, const void *buf, long len) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(1L), "D"(fd), "S"(buf), "d"(len) : "rcx", "r11", "memory");
    return ret;
}
static void sys_exit(long code) {
    __asm__ volatile("syscall" :: "a"(60L), "D"(code) : "rcx", "r11", "memory");
    __builtin_unreachable();
}
#elif defined(__i386__)
static long sys_write(long fd, const void *buf, long len) {
    long ret;
    __asm__ volatile("int $0x80" : "=a"(ret) : "a"(4L), "b"(fd), "c"(buf), "d"(len) : "memory");
    return ret;
}
static void sys_exit(long code) {
    __asm__ volatile("int $0x80" :: "a"(1L), "b"(code) : "memory");
    __builtin_unreachable();
}
#elif defined(__aarch64__)
static long sys_write(long fd, const void *buf, long len) {
    register long x0 __asm__("x0") = fd;
    register long x1 __asm__("x1") = (long)buf;
    register long x2 __asm__("x2") = len;
    register long x8 __asm__("x8") = 64;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
}
static void sys_exit(long code) {
    register long x0 __asm__("x0") = code;
    register long x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" :: "r"(x0), "r"(x8) : "memory");
    __builtin_unreachable();
}
#elif defined(__arm__)
static long sys_write(long fd, const void *buf, long len) {
    register long r0 __asm__("r0") = fd;
    register long r1 __asm__("r1") = (long)buf;
    register long r2 __asm__("r2") = len;
    register long r7 __asm__("r7") = 4;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r7) : "memory");
    return r0;
}
static void sys_exit(long code) {
    register long r0 __asm__("r0") = code;
    register long r7 __asm__("r7") = 1;
    __asm__ volatile("svc #0" :: "r"(r0), "r"(r7) : "memory");
    __builtin_unreachable();
}
#elif defined(__riscv)
static long sys_write(long fd, const void *buf, long len) {
    register long a0 __asm__("a0") = fd;
    register long a1 __asm__("a1") = (long)buf;
    register long a2 __asm__("a2") = len;
    register long a7 __asm__("a7") = 64;
    __asm__ volatile("ecall" : "+r"(a0) : "r"(a1), "r"(a2), "r"(a7) : "memory");
    return a0;
}
static void sys_exit(long code) {
    register long a0 __asm__("a0") = code;
    register long a7 __asm__("a7") = 93;
    __asm__ volatile("ecall" :: "r"(a0), "r"(a7) : "memory");
    __builtin_unreachable();
}
#elif defined(__powerpc__)
static long sys_write(long fd, const void *buf, long len) {
    register long r0 __asm__("r0") = 4;
    register long r3 __asm__("r3") = fd;
    register long r4 __asm__("r4") = (long)buf;
    register long r5 __asm__("r5") = len;
    __asm__ volatile("sc" : "+r"(r3) : "r"(r0), "r"(r4), "r"(r5) : "memory", "cr0");
    return r3;
}
static void sys_exit(long code) {
    register long r0 __asm__("r0") = 1;
    register long r3 __asm__("r3") = code;
    __asm__ volatile("sc" :: "r"(r0), "r"(r3) : "memory", "cr0");
    __builtin_unreachable();
}
#else
#error unsupported benchmark architecture
#endif

#define SIEVE_SIZE 16384
#define MATRIX_SIZE 48
#define REPEATS 64

static unsigned char sieve[SIEVE_SIZE];
static unsigned int matrix_a[MATRIX_SIZE][MATRIX_SIZE];
static unsigned int matrix_b[MATRIX_SIZE][MATRIX_SIZE];
static unsigned int matrix_c[MATRIX_SIZE][MATRIX_SIZE];

static unsigned int run_sieve(void) {
    for (int i = 0; i < SIEVE_SIZE; i++) {
        sieve[i] = 1;
    }
    sieve[0] = 0;
    sieve[1] = 0;
    for (int p = 2; p * p < SIEVE_SIZE; p++) {
        if (sieve[p]) {
            for (int n = p * p; n < SIEVE_SIZE; n += p) {
                sieve[n] = 0;
            }
        }
    }
    unsigned int count = 0;
    for (int i = 0; i < SIEVE_SIZE; i++) {
        count += sieve[i];
    }
    return count;
}

static unsigned int run_matrix(void) {
    for (int i = 0; i < MATRIX_SIZE; i++) {
        for (int j = 0; j < MATRIX_SIZE; j++) {
            matrix_a[i][j] = (unsigned int)(i * 31 + j * 17 + 1);
            matrix_b[i][j] = (unsigned int)(i * 13 + j * 29 + 3);
        }
    }
    for (int i = 0; i < MATRIX_SIZE; i++) {
        for (int j = 0; j < MATRIX_SIZE; j++) {
            unsigned int sum = 0;
            for (int k = 0; k < MATRIX_SIZE; k++) {
                sum += matrix_a[i][k] * matrix_b[k][j];
            }
            matrix_c[i][j] = sum;
        }
    }
    unsigned int checksum = 0;
    for (int i = 0; i < MATRIX_SIZE; i++) {
        for (int j = 0; j < MATRIX_SIZE; j++) {
            checksum = (checksum * 33u) ^ matrix_c[i][j];
        }
    }
    return checksum;
}

static unsigned int run_crc(void) {
    unsigned int crc = 0xFFFFFFFFu;
    for (int i = 0; i < SIEVE_SIZE; i++) {
        crc ^= sieve[i] ? (unsigned int)i : (unsigned int)(i * 7 + 1);
        for (int bit = 0; bit < 8; bit++) {
            crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
        }
    }
    return crc;
}

static char *append_string(char *p, const char *s) {
    while (*s) {
        *p++ = *s++;
    }
    return p;
}

static char *append_uint(char *p, unsigned int value) {
    char tmp[16];
    int n = 0;
    if (value == 0) {
        tmp[n++] = '0';
    }
    while (value > 0) {
        tmp[n++] = (char)('0' + value % 10);
        value /= 10;
    }
    while (n > 0) {
        *p++ = tmp[--n];
    }
    return p;
}

static char *append_hex(char *p, unsigned int value) {
    static const char digits[] = "0123456789abcdef";
    *p++ = '0';
    *p++ = 'x';
    for (int shift = 28; shift >= 0; shift -= 4) {
        *p++ = digits[(value >> shift) & 0xF];
    }
    return p;
}

int main(void) {
    unsigned int checksum = 0;
    for (int repeat = 0; repeat < REPEATS; repeat++) {
        unsigned int primes = run_sieve();
        unsigned int matrix = run_matrix();
        unsigned int crc = run_crc();
        checksum = (checksum * 131u) ^ primes ^ matrix ^ crc;
    }
    char out[128];
    char *p = append_string(out, "bench checksum=");
    p = append_uint(p, checksum);
    p = append_string(p, " ");
    p = append_hex(p, checksum);
    *p++ = '\n';
    sys_write(1, out, p - out);
    sys_exit(0);
    return 0;
}

void _start(void) {
    sys_exit(main());
}
