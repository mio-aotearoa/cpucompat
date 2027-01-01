#include "coremark.h"
#include "core_portme.h"

#if PERFORMANCE_RUN
volatile ee_s32 seed1_volatile = 0;
volatile ee_s32 seed2_volatile = 0;
volatile ee_s32 seed3_volatile = 0x66;
#else
volatile ee_s32 seed1_volatile = 0x3415;
volatile ee_s32 seed2_volatile = 0x3415;
volatile ee_s32 seed3_volatile = 0x66;
#endif
volatile ee_s32 seed4_volatile = ITERATIONS;
volatile ee_s32 seed5_volatile = 0;
ee_u32 default_num_contexts = 1;

static long write_stdout(const void *buffer, long length) {
#if defined(__APPLE__) && defined(__x86_64__)
    long result;
    __asm__ volatile("syscall" : "=a"(result) : "a"(0x2000004L), "D"(1L), "S"(buffer), "d"(length) : "rcx", "r11", "memory");
    return result;
#elif defined(__x86_64__)
    long result;
    __asm__ volatile("syscall" : "=a"(result) : "a"(1L), "D"(1L), "S"(buffer), "d"(length) : "rcx", "r11", "memory");
    return result;
#elif defined(__i386__)
    long result;
    __asm__ volatile("int $0x80" : "=a"(result) : "a"(4L), "b"(1L), "c"(buffer), "d"(length) : "memory");
    return result;
#elif defined(__aarch64__)
    register long x0 __asm__("x0") = 1, x1 __asm__("x1") = (long)buffer, x2 __asm__("x2") = length, x8 __asm__("x8") = 64;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory"); return x0;
#elif defined(__arm__)
    register long r0 __asm__("r0") = 1, r1 __asm__("r1") = (long)buffer, r2 __asm__("r2") = length, r7 __asm__("r7") = 4;
    __asm__ volatile("svc #0" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r7) : "memory"); return r0;
#elif defined(__riscv)
    register long a0 __asm__("a0") = 1, a1 __asm__("a1") = (long)buffer, a2 __asm__("a2") = length, a7 __asm__("a7") = 64;
    __asm__ volatile("ecall" : "+r"(a0) : "r"(a1), "r"(a2), "r"(a7) : "memory"); return a0;
#elif defined(__powerpc__)
    register long r0 __asm__("r0") = 4, r3 __asm__("r3") = 1, r4 __asm__("r4") = (long)buffer, r5 __asm__("r5") = length;
    __asm__ volatile("sc" : "+r"(r3) : "r"(r0), "r"(r4), "r"(r5) : "memory", "cr0"); return r3;
#else
#error unsupported benchmark architecture
#endif
}

void uart_send_char(char c) { write_stdout(&c, 1); }
void portable_init(core_portable *p, int *argc, char *argv[]) { (void)argc; (void)argv; p->portable_id = 1; }
void portable_fini(core_portable *p) { p->portable_id = 0; }
void start_time(void) {}
void stop_time(void) {}
CORE_TICKS get_time(void) { return 10; }
secs_ret time_in_secs(CORE_TICKS ticks) { return (secs_ret)ticks; }
