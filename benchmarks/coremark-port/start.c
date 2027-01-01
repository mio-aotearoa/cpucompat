int main(void);
void _start(void) {
    int code = main();
#if defined(__APPLE__) && defined(__x86_64__)
    __asm__ volatile("syscall" :: "a"(0x2000001L), "D"((long)code) : "rcx", "r11", "memory");
#elif defined(__x86_64__)
    __asm__ volatile("syscall" :: "a"(60L), "D"((long)code) : "rcx", "r11", "memory");
#elif defined(__i386__)
    __asm__ volatile("int $0x80" :: "a"(1L), "b"(code) : "memory");
#elif defined(__aarch64__)
    register long x0 __asm__("x0") = code;
    register long x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" :: "r"(x0), "r"(x8) : "memory");
#elif defined(__arm__)
    register long r0 __asm__("r0") = code;
    register long r7 __asm__("r7") = 1;
    __asm__ volatile("svc #0" :: "r"(r0), "r"(r7) : "memory");
#elif defined(__riscv)
    register long a0 __asm__("a0") = code;
    register long a7 __asm__("a7") = 93;
    __asm__ volatile("ecall" :: "r"(a0), "r"(a7) : "memory");
#elif defined(__powerpc__)
    register long r0 __asm__("r0") = 1;
    register long r3 __asm__("r3") = code;
    __asm__ volatile("sc" :: "r"(r0), "r"(r3) : "memory");
#endif
    for (;;) {}
}
