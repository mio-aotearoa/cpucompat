static long sys_write(long fd, const char *buf, long len) {
    long ret;
    __asm__ volatile("syscall" : "=a"(ret) : "a"(1L), "D"(fd), "S"(buf), "d"(len)
                     : "rcx", "r11", "memory");
    return ret;
}
static void sys_exit(long code) {
    __asm__ volatile("syscall" :: "a"(60L), "D"(code) : "rcx", "r11");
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
