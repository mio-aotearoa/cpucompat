int main(void);
void _start(void) {
    int code = main();
#if defined(__APPLE__) && defined(__x86_64__)
    __asm__ volatile("syscall" :: "a"(0x2000001L), "D"((long)code) : "rcx", "r11", "memory");
#elif defined(__x86_64__)
    __asm__ volatile("syscall" :: "a"(60L), "D"((long)code) : "rcx", "r11", "memory");
#elif defined(__i386__)
    __asm__ volatile("int $0x80" :: "a"(1L), "b"(code) : "memory");
#endif
    for (;;) {}
}
