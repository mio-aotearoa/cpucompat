/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

/*
 * PID 1 of the RISC-V Linux boot fixture. It checks that the guest kernel gives a
 * working user space (demand paging, copy-on-write, timer, preemption, pipes,
 * signals, procfs), prints one line per check and powers the machine off.
 * Freestanding: it uses no libc.
 */

typedef unsigned long u64;
typedef long i64;

enum {
    SYS_ioctl = 29, SYS_mkdirat = 34, SYS_mount = 40, SYS_openat = 56, SYS_close = 57, SYS_pipe2 = 59,
    SYS_read = 63, SYS_write = 64, SYS_exit = 93, SYS_nanosleep = 101,
    SYS_clock_gettime = 113, SYS_syslog = 116, SYS_kill = 129, SYS_reboot = 142, SYS_uname = 160,
    SYS_getpid = 172, SYS_munmap = 215, SYS_clone = 220, SYS_mmap = 222, SYS_wait4 = 260,
};

static i64 call(i64 n, i64 a, i64 b, i64 c, i64 d, i64 e, i64 f) {
    register i64 a7 __asm__("a7") = n;
    register i64 a0 __asm__("a0") = a;
    register i64 a1 __asm__("a1") = b;
    register i64 a2 __asm__("a2") = c;
    register i64 a3 __asm__("a3") = d;
    register i64 a4 __asm__("a4") = e;
    register i64 a5 __asm__("a5") = f;
    __asm__ volatile("ecall" : "+r"(a0)
                     : "r"(a7), "r"(a1), "r"(a2), "r"(a3), "r"(a4), "r"(a5) : "memory");
    return a0;
}

#define call0(n) call(n, 0, 0, 0, 0, 0, 0)
#define call1(n, a) call(n, (i64)(a), 0, 0, 0, 0, 0)
#define call2(n, a, b) call(n, (i64)(a), (i64)(b), 0, 0, 0, 0)
#define call3(n, a, b, c) call(n, (i64)(a), (i64)(b), (i64)(c), 0, 0, 0)
#define call4(n, a, b, c, d) call(n, (i64)(a), (i64)(b), (i64)(c), (i64)(d), 0, 0)

void *memset(void *p, int v, u64 n) {
    for (volatile char *c = p; n--;) *c++ = (char)v;
    return p;
}

static u64 length(const char *s) {
    u64 n = 0;
    while (s[n]) n++;
    return n;
}

static void print(const char *s) { call3(SYS_write, 1, s, length(s)); }

static int failures;

static void check(const char *name, int ok) {
    print("cpucompat-init: ");
    print(name);
    print(ok ? ": ok\n" : ": FAILED\n");
    if (!ok) failures++;
}

static int starts_with(const char *s, const char *prefix) {
    while (*prefix) if (*s++ != *prefix++) return 0;
    return 1;
}

static i64 fork(void) { return call(SYS_clone, 17 /* SIGCHLD */, 0, 0, 0, 0, 0); }

static int wait_for(i64 pid) {
    int status = -1;
    return call4(SYS_wait4, pid, &status, 0, 0) == pid ? status : -1;
}

static int check_uname(void) {
    static char names[6][65];
    if (call1(SYS_uname, names) != 0) return 0;
    print("cpucompat-init: ");
    print(names[0]);
    print(" ");
    print(names[2]);
    print(" ");
    print(names[4]);
    print("\n");
    return starts_with(names[0], "Linux") && starts_with(names[4], "riscv64");
}

static int check_paging(void) {
    u64 size = 1 << 20;
    i64 p = call(SYS_mmap, 0, size, 3, 0x22 /* private, anonymous */, -1, 0);
    if (p < 0 && p > -4096) return 0;
    volatile u64 *words = (volatile u64 *)p;
    for (u64 i = 0; i < size / 8; i += 64) {
        if (words[i] != 0) return 0;
        words[i] = i * 0x9E3779B97F4A7C15UL;
    }
    for (u64 i = 0; i < size / 8; i += 64)
        if (words[i] != i * 0x9E3779B97F4A7C15UL) return 0;
    return call2(SYS_munmap, p, size) == 0;
}

static volatile int shared = 1;

static int check_fork(void) {
    i64 pid = fork();
    if (pid == 0) {
        shared = 2; /* must not be visible in the parent */
        call1(SYS_exit, shared == 2 ? 42 : 1);
    }
    return pid > 0 && wait_for(pid) == 42 << 8 && shared == 1;
}

static int check_pipe(void) {
    int fds[2];
    char buffer[8] = {0};
    if (call2(SYS_pipe2, fds, 0) != 0) return 0;
    i64 pid = fork();
    if (pid == 0) {
        call3(SYS_write, fds[1], "hello", 5);
        call1(SYS_exit, 0);
    }
    int ok = call3(SYS_read, fds[0], buffer, 5) == 5 && starts_with(buffer, "hello");
    return ok && wait_for(pid) == 0;
}

static int check_sleep(void) {
    i64 before[2], after[2], delay[2] = {0, 20 * 1000 * 1000};
    call2(SYS_clock_gettime, 1, before);
    if (call2(SYS_nanosleep, delay, 0) != 0) return 0;
    call2(SYS_clock_gettime, 1, after);
    return (after[0] - before[0]) * 1000000000 + after[1] - before[1] >= delay[1];
}

/* The child never enters the kernel by itself, so only a timer interrupt can stop it. */
static int check_preemption(void) {
    i64 pid = fork();
    if (pid == 0)
        for (;;) __asm__ volatile("");
    i64 delay[2] = {0, 20 * 1000 * 1000};
    call2(SYS_nanosleep, delay, 0);
    return call2(SYS_kill, pid, 9) == 0 && wait_for(pid) == 9;
}

/* A bad access must kill the child with SIGSEGV and leave the system running. */
static int check_segfault(void) {
    i64 pid = fork();
    if (pid == 0) {
        *(volatile int *)8 = 1;
        call1(SYS_exit, 0);
    }
    return (wait_for(pid) & 0x7F) == 11;
}

static int check_procfs(void) {
    static char buffer[256];
    call3(SYS_mkdirat, -100, "/proc", 0755);
    if (call(SYS_mount, (i64)"proc", (i64)"/proc", (i64)"proc", 0, 0, 0) != 0) return 0;
    i64 fd = call4(SYS_openat, -100, "/proc/version", 0, 0);
    if (fd < 0) return 0;
    i64 n = call3(SYS_read, fd, buffer, sizeof buffer - 1);
    call1(SYS_close, fd);
    return n > 0 && starts_with(buffer, "Linux version ");
}

void _start(void) {
    /* Kernel messages go to the same UART and could split the lines printed here. */
    call3(SYS_syslog, 8 /* console level */, 0, 4 /* errors only */);
    check("pid 1", call0(SYS_getpid) == 1);
    check("uname", check_uname());
    check("paging", check_paging());
    check("fork", check_fork());
    check("pipe", check_pipe());
    check("sleep", check_sleep());
    check("preemption", check_preemption());
    check("segfault", check_segfault());
    check("procfs", check_procfs());
    print(failures ? "cpucompat-init: userspace FAILED\n" : "cpucompat-init: userspace ok\n");
    call3(SYS_ioctl, 1, 0x5409 /* TCSBRK: wait until the console has sent everything */, 1);
    call4(SYS_reboot, 0xfee1dead, 672274793, 0x4321fedc /* power off */, 0);
    call1(SYS_exit, 1);
}
