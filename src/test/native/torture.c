/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
/* Freestanding test program: each group prints a hash of its results,
 * which must match the output recorded under QEMU user mode. */
typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;
typedef unsigned long long u64;
typedef signed char s8;
typedef short s16;
typedef int s32;
typedef long long s64;
typedef unsigned long ul;
#if defined(__x86_64__)
static long sys(long n, long a, long b, long c) {
    long r;
    __asm__ volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c) : "rcx", "r11", "memory");
    return r;
}
#define W 1
#define X 60
__asm__(".globl _start\n_start: xor %ebp,%ebp\n and $-16,%rsp\n call cmain\n");
#elif defined(__i386__)
static long sys(long n, long a, long b, long c) {
    long r;
    __asm__ volatile("int $0x80" : "=a"(r) : "a"(n), "b"(a), "c"(b), "d"(c) : "memory");
    return r;
}
#define W 4
#define X 1
__asm__(".globl _start\n_start: and $-16,%esp\n call cmain\n");
#elif defined(__aarch64__)
static long sys(long n, long a, long b, long c) {
    register long x8 __asm__("x8") = n, x0 __asm__("x0") = a, x1 __asm__("x1") = b,
                     x2 __asm__("x2") = c;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}
#define W 64
#define X 93
__asm__(".globl _start\n_start: bl cmain\n");
#elif defined(__arm__)
static long sys(long n, long a, long b, long c) {
    register long r7 __asm__("r7") = n, r0 __asm__("r0") = a, r1 __asm__("r1") = b,
                     r2 __asm__("r2") = c;
    __asm__ volatile("svc 0" : "+r"(r0) : "r"(r7), "r"(r1), "r"(r2) : "memory");
    return r0;
}
#define W 4
#define X 1
__asm__(".globl _start\n_start: bl cmain\n");
#elif defined(__riscv)
static long sys(long n, long a, long b, long c) {
    register long a7 __asm__("a7") = n, a0 __asm__("a0") = a, a1 __asm__("a1") = b,
                     a2 __asm__("a2") = c;
    __asm__ volatile("ecall" : "+r"(a0) : "r"(a7), "r"(a1), "r"(a2) : "memory");
    return a0;
}
#define W 64
#define X 93
__asm__(".globl _start\n_start: call cmain\n");
#elif defined(__powerpc__)
static long sys(long n, long a, long b, long c) {
    register long r0 __asm__("r0") = n, r3 __asm__("r3") = a, r4 __asm__("r4") = b,
                     r5 __asm__("r5") = c;
    __asm__ volatile("sc\n bns+ 1f\n neg 3,3\n1:"
                     : "+r"(r0), "+r"(r3), "+r"(r4), "+r"(r5)::"memory", "cr0", "ctr", "xer", "r6",
                       "r7", "r8", "r9", "r10", "r11", "r12");
    return r3;
}
#define W 4
#define X 1
#if defined(__powerpc64__)
__asm__(".globl _start\n_start: addis 2,12,.TOC.-_start@ha\n addi 2,2,.TOC.-_start@l\n li 0,0\n "
        "stdu 1,-128(1)\n bl cmain\n nop\n");
#else
__asm__(".globl _start\n_start: li 0,0\n stwu 1,-32(1)\n bl cmain\n");
#endif
#endif
#define NI __attribute__((noinline))
void *memcpy(void *d, const void *s, ul n) {
    u8 *a = d;
    const u8 *b = s;
    while (n--) {
        *a++ = *b++;
        __asm__ volatile("" ::: "memory");
    }
    return d;
}
void *memset(void *d, int c, ul n) {
    u8 *a = d;
    while (n--) {
        *a++ = c;
        __asm__ volatile("" ::: "memory");
    }
    return d;
}
static u64 h;
static NI void mix(u64 v) {
    h ^= v;
    h *= 0x100000001b3ULL;
    h ^= h >> 29;
}
static NI void out(const char *name) {
    char b[64];
    int n = 0;
    while (name[n]) {
        b[n] = name[n];
        n++;
    }
    b[n++] = ' ';
    for (int i = 60; i >= 0; i -= 4)
        b[n++] = "0123456789abcdef"[(h >> i) & 15];
    b[n++] = '\n';
    sys(W, 1, (long)b, n);
    h = 0xcbf29ce484222325ULL;
}
static u64 rs = 0x9E3779B97F4A7C15ULL;
static u64 rnd(void) {
    rs ^= rs << 13;
    rs ^= rs >> 7;
    rs ^= rs << 17;
    return rs;
}
static const u64 edge[] = {0,
                           1,
                           2,
                           0x7f,
                           0x80,
                           0xff,
                           0x7fff,
                           0x8000,
                           0xffff,
                           0x7fffffff,
                           0x80000000ULL,
                           0xffffffffULL,
                           0x100000000ULL,
                           0x7fffffffffffffffULL,
                           0x8000000000000000ULL,
                           ~0ULL,
                           ~1ULL,
                           0xffffffff80000000ULL,
                           0xfffffffffffffff8ULL,
                           0xffffffff00000000ULL};
#define NE 20
static u64 pick(void) {
    u64 r = rnd();
    return (r & 3) ? rnd() >> ((r >> 8) & 63) : edge[(r >> 8) % NE];
}
#define OPS(T, U, S, bits)                                                                         \
    static NI void t_##T(void) {                                                                   \
        for (int i = 0; i < N; i++) {                                                              \
            U a = (U)pick(), b = (U)pick();                                                        \
            S x = (S)a, y = (S)b;                                                                  \
            int n = b & (bits - 1);                                                                \
            mix((U)(a + b));                                                                       \
            mix((U)(a - b));                                                                       \
            mix((U)(a * b));                                                                       \
            mix((U)(a & ~b));                                                                      \
            mix((U)(a | ~b));                                                                      \
            mix((U) ~(a ^ b));                                                                     \
            mix((U)(a << n));                                                                      \
            mix((U)(a >> n));                                                                      \
            mix((u64)(s64)(S)(x >> n));                                                            \
            mix((U)((a << n) | (a >> ((bits - n) & (bits - 1)))));                                 \
            if (b) {                                                                               \
                mix((U)(a / b));                                                                   \
                mix((U)(a % b));                                                                   \
                if (!(y == -1)) {                                                                  \
                    mix((u64)(s64)(S)(x / y));                                                     \
                    mix((u64)(s64)(S)(x % y));                                                     \
                }                                                                                  \
            }                                                                                      \
            mix(a < b);                                                                            \
            mix(a <= b);                                                                           \
            mix(x < y);                                                                            \
            mix(x <= y);                                                                           \
            mix(a == b);                                                                           \
            mix((u64)(s64)(x < y ? x : y));                                                        \
            mix(a > b ? a : b);                                                                    \
            mix((u64)(s64)(S)(x / 8));                                                             \
            mix((u64)(s64)(S)(x % 16));                                                            \
            mix((u64)(s64)(S)(x / 7));                                                             \
            mix((U)(a / 10));                                                                      \
            mix((u64)(s64)(S) - x);                                                                \
            mix((u64)(s64)(x < 0 ? (S) - x : x));                                                  \
            if (x < 0 && y > 5)                                                                    \
                mix(3);                                                                            \
            if ((a & b) == 0)                                                                      \
                mix(5);                                                                            \
            if ((x + 0) > -3)                                                                      \
                mix(7);                                                                            \
            if (a > 100 || b < 3)                                                                  \
                mix(9);                                                                            \
            if (x == 5 && y != 9)                                                                  \
                mix(11);                                                                           \
        }                                                                                          \
        out(#T);                                                                                   \
    }
#define N 1500
OPS(w8, u8, s8, 8)
OPS(w16, u16, s16, 16) OPS(w32, u32, s32, 32) OPS(w64, u64, s64, 64) static NI void t_carry(void) {
    for (int i = 0; i < N; i++) {
        u64 a = pick(), b = pick();
        u32 c = a, d = b;
        u64 r;
        u32 q;
        s64 sr;
        s32 sq;
        mix(__builtin_add_overflow(a, b, &r));
        mix(r);
        mix(__builtin_sub_overflow(a, b, &r));
        mix(r);
        mix(__builtin_add_overflow(c, d, &q));
        mix(q);
        mix(__builtin_sub_overflow(c, d, &q));
        mix(q);
        mix(__builtin_add_overflow((s64)a, (s64)b, &sr));
        mix(sr);
        mix(__builtin_sub_overflow((s64)a, (s64)b, &sr));
        mix(sr);
        mix(__builtin_add_overflow((s32)c, (s32)d, &sq));
        mix(sq);
        mix(__builtin_sub_overflow((s32)c, (s32)d, &sq));
        mix(sq);
        mix(__builtin_mul_overflow((s32)c, (s32)d, &sq));
        mix(sq);
        mix(__builtin_mul_overflow(c, d, &q));
        mix(q);
        mix((u64)c * d);
        mix((u64)((s64)(s32)c * (s32)d));
        mix(((u64)c * d) >> 32);
        mix(((s64)(s32)c * (s32)d) >> 32);
        mix(a * c + b);
        mix(a - (u64)c * d);
        mix((u32)(b - c * d));
    }
    out("carry");
}
#ifdef __SIZEOF_INT128__
typedef unsigned __int128 u128;
typedef __int128 s128;
static NI void t_128(void) {
    for (int i = 0; i < N; i++) {
        u64 a = pick(), b = pick(), c = pick(), d = pick();
        u128 x = ((u128)a << 64) | b, y = ((u128)c << 64) | d;
        int n = c & 127;
        u128 r[] = {x + y,
                    x - y,
                    x * y,
                    (u128)a * b,
                    (u128)((s128)(s64)a * (s64)b),
                    (u128)((s128)(s64)a * (u128)b),
                    x << n,
                    x >> n,
                    (u128)((s128)x >> n),
                    (u128) - (s128)x,
                    y ? x / y : 0,
                    y ? x % y : 0};
        for (int j = 0; j < 12; j++) {
            mix((u64)r[j]);
            mix((u64)(r[j] >> 64));
        }
        mix(x < y);
        mix((s128)x < (s128)y);
    }
    out("i128");
}
#else
static NI void t_128(void) {
    h = 0;
    out("i128-none");
}
#endif
static NI void t_bits(void) {
    for (int i = 0; i < N; i++) {
        u64 a = pick();
        u32 c = a >> 7;
        u16 e = a;
        mix(__builtin_bswap64(a));
        mix(__builtin_bswap32(c));
        mix(__builtin_bswap16(e));
        if (a) {
            mix(__builtin_clzll(a));
            mix(__builtin_ctzll(a));
        }
        if (c) {
            mix(__builtin_clz(c));
            mix(__builtin_ctz(c));
        }
        mix(__builtin_popcountll(a));
        mix(__builtin_popcount(c));
        mix(__builtin_parity(c));
        mix(__builtin_bitreverse32(c));
        mix(__builtin_bitreverse64(a));
        mix((s8)a);
        mix((s16)a);
        mix((s32)a);
        mix((s64)(s8)c);
        mix(__builtin_clrsbll(a));
        mix(__builtin_clrsb(c));
        mix((c & 0x00ff00ff) | ((u32)a & 0xff00ff00));
        mix((a >> 13) & 0x3ff);
        mix((c >> 5) & 0x7f);
        mix((c & ~0x3f0u) | (((u32)a & 0x3f) << 4));
        mix((s32)(c << 11) >> 20);
        mix((s64)(a << 9) >> 40);
        mix((a & ~0xff000ULL) | ((a & 0xff) << 12));
    }
    out("bits");
}
struct S {
    u8 a;
    u16 b;
    u32 c;
    u64 d;
    s8 e;
    s16 f;
    s32 g;
    s64 i;
    u32 x : 5, y : 11, z : 16;
    s32 p : 7, q : 9, r : 16;
};
static struct S g[16];
static u8 buf[512];
static NI void t_mem(void) {
    for (int i = 0; i < N; i++) {
        u64 a = pick();
        struct S *s = &g[a & 15];
        struct S *t = &g[(a >> 4) & 15];
        s->a += a;
        s->b ^= a >> 3;
        s->c -= a >> 5;
        s->d += t->c * a;
        s->e += t->a;
        s->f -= t->e;
        s->g += t->f;
        s->i += t->g;
        s->x += a;
        s->y ^= a >> 9;
        s->z += t->x;
        s->p += a >> 2;
        s->q -= t->p;
        s->r += t->q;
        mix(s->a + s->b);
        mix(s->c);
        mix(s->d);
        mix(s->e);
        mix(s->f);
        mix(s->g);
        mix(s->i);
        mix(s->x);
        mix(s->y);
        mix(s->z);
        mix(s->p);
        mix(s->q);
        mix(s->r);
        struct S k = *s;
        *t = k;
        mix(t->e + t->i);
        int o = (a >> 9) % 480;
        u8 *p = buf + o;
        p[0] = a;
        p[1] = a >> 8;
        p[2] ^= a;
        for (int j = 0; j < 20; j++)
            p[j] += j + p[j + 3];
        s16 *w = (s16 *)(buf + (o & ~1));
        w[1] -= w[2];
        mix(w[1]);
        s32 *v = (s32 *)(buf + (o & ~3));
        v[2] += v[0];
        mix(v[2]);
    }
    for (int i = 0; i < 512; i++)
        mix(buf[i]);
    out("mem");
}
static NI u64 sw(u32 k, u64 a) {
    switch (k) {
    case 0:
        return a + 1;
    case 1:
        return a * 3;
    case 2:
        return a >> 2;
    case 3:
        return ~a;
    case 4:
        return a << 3;
    case 5:
        return a ^ 0x5555;
    case 6:
        return -a;
    case 7:
        return a % 1000;
    case 8:
        return a / 3;
    default:
        return k;
    }
}
static NI u64 add1(u64 a) { return a + 1; }
static NI u64 neg1(u64 a) { return ~a; }
static NI u64 rot1(u64 a) { return a << 1 | a >> 63; }
static u64 (*volatile const fn[])(u64) = {add1, neg1, rot1, add1};
static NI u64 rec(u32 n, u64 a) { return n < 2 ? a : rec(n - 1, a * 3) + rec(n - 2, a ^ n); }
static NI u64 many(u64 a, u32 b, u8 c, s16 d, u64 e, s32 f, u64 g, s8 hh, u32 i, u64 j) {
    return a + b * 3 + c * 5 + d * 7 + e * 11 + f * 13 + g * 17 + hh * 19 + i * 23 + j * 29;
}
static NI void t_ctl(void) {
    for (int i = 0; i < N; i++) {
        u64 a = pick();
        mix(sw(a % 12, a));
        mix(fn[(a >> 3) & 3](a));
        mix(many(a, a, a, a, a >> 1, a, a >> 2, a, a, a >> 3));
    }
    mix(rec(14, pick()));
    out("ctl");
}
static NI void t_sort(void) {
    static s32 v[200];
    static u16 w[200];
    for (int i = 0; i < 200; i++) {
        v[i] = pick();
        w[i] = pick();
    }
    for (int i = 1; i < 200; i++) {
        s32 k = v[i];
        int j = i;
        while (j > 0 && v[j - 1] > k) {
            v[j] = v[j - 1];
            j--;
        }
        v[j] = k;
    }
    for (int i = 1; i < 200; i++) {
        u16 k = w[i];
        int j = i;
        while (j > 0 && w[j - 1] > k) {
            w[j] = w[j - 1];
            j--;
        }
        w[j] = k;
    }
    for (int i = 0; i < 200; i++) {
        mix(v[i]);
        mix(w[i]);
    }
    out("sort");
}
static NI void t_err(void) {
    mix(sys(W, 99, (long)buf, 1) == -9);
    mix(sys(W, 1, 0, 1) == -14);
    out("errno");
}
#ifndef NOMAIN
__attribute__((used)) void cmain(void) {
    h = 0xcbf29ce484222325ULL;
    t_w8();
    t_w16();
    t_w32();
    t_w64();
    t_carry();
    t_128();
    t_bits();
    t_mem();
    t_ctl();
    t_sort();
    t_err();
    sys(X, 42, 0, 0);
    for (;;)
        ;
}
#endif
