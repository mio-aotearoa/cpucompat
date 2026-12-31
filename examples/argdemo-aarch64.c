static long sys_write(long fd, const char *buf, long len) {
    register long x0 __asm__("x0") = fd;
    register long x1 __asm__("x1") = (long) buf;
    register long x2 __asm__("x2") = len;
    register long x8 __asm__("x8") = 64;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
}
static void sys_exit(long code) {
    register long x0 __asm__("x0") = code;
    register long x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" :: "r"(x0), "r"(x8));
    __builtin_unreachable();
}
static long compute(long n) {
    long total = 0;
    for (long i = 1; i <= n; i++) {
        if (i % 3 == 0) total += i;
        else total += i * 2;
    }
    return total;
}
static char *append_uint(char *p, unsigned long v) {
    char tmp[24]; int n = 0;
    if (v == 0) tmp[n++] = '0';
    while (v > 0) { tmp[n++] = (char)('0' + v % 10); v /= 10; }
    while (n > 0) *p++ = tmp[--n];
    return p;
}
int main(int argc, char **argv) {
    char buf[128]; char *p = buf;
    const char *s = "sum="; while (*s) *p++ = *s++;
    p = append_uint(p, (unsigned long)compute(100));
    *p++ = ' '; const char *t = "argc="; while (*t) *p++ = *t++;
    p = append_uint(p, (unsigned long)argc);
    for (int i = 0; i < argc; i++) { *p++ = ' '; char *a = argv[i]; while (*a) *p++ = *a++; }
    *p++ = '\n';
    sys_write(1, buf, p - buf);
    return argc == 3 ? 7 : 9;
}
long start_c(unsigned long *sp) {
    int argc = (int) sp[0];
    char **argv = (char **) (sp + 1);
    return main(argc, argv);
}
