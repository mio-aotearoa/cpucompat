/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
/* Instruction-level tests: runs single instructions on random and edge-case operands
 * and hashes their results and defined flags. Undefined results are masked out. */
#define NOMAIN
#include "torture.c"
#define LOOP(name, ...)                                                                            \
    static NI void name(void) {                                                                    \
        for (int i = 0; i < 800; i++) {                                                            \
            ul a = pick(), b = pick(), c = pick();                                                 \
            __VA_ARGS__;                                                                           \
        }                                                                                          \
        out(#name);                                                                                \
    }
#if defined(__x86_64__) || defined(__i386__)
#define CC 1
/* f: flag mask; flags seeded by popf */
#ifdef __x86_64__
#define PF "pushfq\n pop %1\n"
#define SETF "push %3\n popfq\n"
#else
#define PF "pushfl\n pop %1\n"
#define SETF "push %3\n popfl\n"
#endif
#define BIN(ins, M)                                                                                \
    {                                                                                              \
        ul r = a, f, in = (c & 0x8d5) | 0x202;                                                     \
        __asm__ volatile(SETF ins "\n" PF : "+a"(r), "=&d"(f) : "c"(b), "S"(in) : "memory", "cc"); \
        mix(r);                                                                                    \
        mix(f & (M));                                                                              \
    }
#define ALLF 0x8d5
#define NOAF 0x8c5
#define W3(op, M)                                                                                  \
    BIN(op "b %%cl,%%al", M)                                                                       \
    BIN(op "b %%ch,%%ah", M) BIN(op "w %%cx,%%ax", M) BIN(op "l %%ecx,%%eax", M)
LOOP(alu, W3("add", ALLF) W3("adc", ALLF) W3("sub", ALLF) W3("sbb", ALLF) W3("cmp", ALLF)
              W3("and", NOAF) W3("or", NOAF) W3("xor", NOAF) W3("test", NOAF))
LOOP(unary, BIN("incb %%ah", ALLF) BIN("decw %%ax", ALLF) BIN("incl %%eax", ALLF)
                BIN("negb %%al", ALLF) BIN("negl %%eax", ALLF) BIN("notw %%ax", ALLF)
                    BIN("cmc", ALLF) BIN("clc", ALLF) BIN("stc", ALLF))
#define SH(op, M1, MN)                                                                             \
    BIN(op "b $1,%%al", M1)                                                                        \
    BIN(op "w $1,%%ax", M1) BIN(op "l $1,%%eax", M1) BIN(op "b %%cl,%%al", MN)                     \
        BIN(op "w %%cl,%%ax", MN) BIN(op "l %%cl,%%eax", MN)
LOOP(rot,
     SH("rol", 0x8d5, 0xd5) SH("ror", 0x8d5, 0xd5) SH("rcl", 0x8d5, 0xd5) SH("rcr", 0x8d5, 0xd5))
LOOP(shft, b &= (b & 0x20) ? 0x1f : 7;
     SH("shl", 0x8c5, 0xc5) SH("shr", 0x8c5, 0xc5) SH("sar", 0x8c5, 0xc5))
LOOP(shd, BIN("shldl $1,%%ecx,%%eax", 0x8c5) BIN("shrdl $1,%%ecx,%%eax", 0x8c5)
              BIN("shldl $7,%%ecx,%%eax", 0xc5) BIN("shrdl $31,%%ecx,%%eax", 0xc5)
                  BIN("shldl %%cl,%%ecx,%%eax", 0xc5) BIN("shrdl %%cl,%%ecx,%%eax", 0xc5)
                      BIN("shldw $5,%%cx,%%ax", 0xc5) BIN("shrdw $16,%%cx,%%ax", 0))
LOOP(cmv,
     BIN("cmovcl %%ecx,%%eax", ALLF) BIN("cmovlw %%cx,%%ax", ALLF) BIN("cmovpl %%ecx,%%eax", ALLF)
         BIN("setg %%ah", ALLF) BIN("btl %%ecx,%%eax", 1) BIN("btsl $9,%%eax", 1)
             BIN("btrl %%ecx,%%eax", 1) BIN("btcw %%cx,%%ax", 1) BIN("imull %%ecx,%%eax", 0x801)
                 BIN("imulw $-77,%%cx,%%ax", 0x801) BIN("bswapl %%eax", 0) BIN("cwtl", 0)
                     BIN("xchgb %%ah,%%cl\n xchgb %%ah,%%cl", 0))
#ifdef __x86_64__
LOOP(q, BIN("addq %%rcx,%%rax", ALLF) BIN("adcq %%rcx,%%rax", ALLF) BIN("sbbq %%rcx,%%rax", ALLF)
            BIN("negq %%rax", ALLF) BIN("rolq %%cl,%%rax", 0xd5) BIN("rcrq %%cl,%%rax", 0xd5)
                BIN("rclq $1,%%rax", 0x8d5) BIN("shlq %%cl,%%rax", 0) BIN("sarq %%cl,%%rax", 0)
                    BIN("shldq %%cl,%%rcx,%%rax", 0) BIN("imulq %%rcx,%%rax", 0x801)
                        BIN("imulq $-1234567,%%rcx,%%rax", 0x801) BIN("cmovbel %%ecx,%%eax", ALLF))
LOOP(
    dq, if (b) {
        ul q, r;
        ul hi = (c & 1) ? 0 : c % b;
        __asm__("divq %4" : "=a"(q), "=d"(r) : "a"(a), "d"(hi), "r"(b) : "cc");
        mix(q);
        mix(r);
        if (!(a == 1ul << 63 && b == -1ul)) {
            __asm__("cqto\n idivq %3" : "=a"(q), "=&d"(r) : "a"(a), "r"(b) : "cc");
            mix(q);
            mix(r);
        }
    })
#endif
static u8 x1[600], x2[600];
LOOP(
    str, if (i < 200) {
        for (int k = 0; k < 600; k++) {
            x1[k] = (k * 7 + i) >> 3;
            x2[k] = x1[k];
        }
        x2[a % 500] ^= b & 1;
        void *s = x1 + (a % 50), *d = x2 + (b % 50);
        ul n = c % 100;
        void *S0 = s;
        void *D0 = d;
        ul n0 = n, f;
        __asm__ volatile("rep movsb" : "+S"(s), "+D"(d), "+c"(n)::"memory");
        mix(n);
        mix((u8 *)s - x1);
        mix((u8 *)d - x2);
        s = S0;
        d = D0;
        n = n0;
        __asm__ volatile("repe cmpsb\n"
                         "pushf\n pop %3"
                         : "+S"(s), "+D"(d), "+c"(n), "=r"(f)::"memory", "cc");
        mix(n);
        mix((u8 *)s - x1);
        if (n0)
            mix(f & ALLF);
        d = D0;
        n = n0;
        __asm__ volatile("repne scasb" : "+D"(d), "+c"(n) : "a"(a) : "memory", "cc");
        mix(n);
        mix((u8 *)d - x2);
        d = D0;
        n = n0;
        __asm__ volatile("rep stosl" : "+D"(d), "+c"(n) : "a"(b) : "memory");
        mix((u8 *)d - x2);
        s = x1 + 300;
        d = x2 + 310;
        n = n0;
        __asm__ volatile("std\n rep movsw\n cld" : "+S"(s), "+D"(d), "+c"(n)::"memory");
        mix((u8 *)s - x1);
        ul r = a;
        __asm__ volatile("lodsb\n lodsw" : "+S"(s), "+a"(r)::"memory");
        mix(r);
        for (int k = 0; k < 600; k++)
            mix(x2[k]);
    })
#define RUN                                                                                        \
    alu();                                                                                         \
    unary();                                                                                       \
    rot();                                                                                         \
    shft();                                                                                        \
    shd();                                                                                         \
    cmv();                                                                                         \
    str();
#ifdef __x86_64__
#define RUN2                                                                                       \
    q();                                                                                           \
    dq();
#endif
#elif defined(__aarch64__)
#define B(ins)                                                                                     \
    {                                                                                              \
        ul r = c, f;                                                                               \
        __asm__ volatile("msr nzcv,%4\n"                                                           \
                         "nop"                                                                     \
                         : "=r"(r)                                                                 \
                         : "0"(r), "r"(a), "r"(b), "r"(c & 0xf0000000)                             \
                         : "cc");                                                                  \
    }
#define N3(ins)                                                                                    \
    {                                                                                              \
        ul r = c, f;                                                                               \
        __asm__ volatile("cmp %x2,%x3\n" ins                                                       \
                         "\n cset %x1,mi\n cinc %x1,%x1,eq\n add %x1,%x1,%x1\n cinc %x1,%x1,cs\n " \
                         "add %x1,%x1,%x1\n cinc %x1,%x1,vs"                                       \
                         : "+r"(r), "=&r"(f)                                                       \
                         : "r"(a), "r"(b)                                                          \
                         : "cc");                                                                  \
        mix(r);                                                                                    \
        mix(f);                                                                                    \
    }
LOOP(fl, N3("adds %x0,%x2,%x3") N3("subs %w0,%w2,%w3") N3("adds %w0,%w2,%w3") N3("adcs %x0,%x2,%x3")
             N3("adcs %w0,%w2,%w3") N3("sbcs %x0,%x2,%x3") N3("sbc %w0,%w2,%w3")
                 N3("ccmp %x2,%x3,#5,lt") N3("ccmn %w2,%w3,#10,hi") N3("ccmp %w2,#17,#3,ne")
                     N3("ccmn %x2,#31,#12,ge") N3("ands %w0,%w2,%w3,lsl #3")
                         N3("bics %x0,%x2,%x3,ror #9") N3("cmn %x2,%w3,sxtb #2")
                             N3("subs %x0,%x2,%w3,uxth #1") N3("add xzr,%x2,%x3"))
LOOP(bt,
     N3("rbit %x0,%x2") N3("rbit %w0,%w2") N3("rev16 %x0,%x2") N3("rev16 %w0,%w2")
         N3("rev32 %x0,%x2") N3("rev %x0,%x2") N3("rev %w0,%w2") N3("clz %x0,%x2") N3("clz %w0,%w2")
             N3("cls %x0,%x2") N3("cls %w0,%w2") N3("bfi %x0,%x2,#7,#40") N3("bfxil %w0,%w2,#5,#9")
                 N3("sbfiz %x0,%x2,#9,#33") N3("sbfx %w0,%w2,#3,#20") N3("extr %x0,%x2,%x3,#13")
                     N3("ror %w0,%w2,%w3") N3("eor %w0,%w2,#0x33333333")
                         N3("orr %x0,%x2,#0x7f807f807f807f80") N3("and %w0,%w2,#0xe000000f")
                             N3("csneg %w0,%w2,%w3,le") N3("csinv %x0,%x2,%x3,vs")
                                 N3("smull %x0,%w2,%w3") N3("umsubl %x0,%w2,%w3,%x0")
                                     N3("smulh %x0,%x2,%x3") N3("umulh %x0,%x2,%x3")
                                         N3("bti c\n dmb ish\n isb\n hint #25"))
#define RUN                                                                                        \
    fl();                                                                                          \
    bt();
#elif defined(__arm__)
#define N3(ins)                                                                                    \
    {                                                                                              \
        ul r = c, f;                                                                               \
        __asm__ volatile(                                                                          \
            "cmp %2,%3\n" ins                                                                      \
            "\n mov %1,#0\n orrmi %1,%1,#8\n orreq %1,%1,#4\n orrcs %1,%1,#2\n orrvs %1,%1,#1"     \
            : "+r"(r), "=&r"(f)                                                                    \
            : "r"(a), "r"(b)                                                                       \
            : "cc");                                                                               \
        mix(r);                                                                                    \
        mix(f);                                                                                    \
    }
#define L3(ins)                                                                                    \
    {                                                                                              \
        ul r = c, f = a ^ b;                                                                       \
        __asm__ volatile(ins : "+r"(r), "+r"(f) : "r"(a), "r"(b) : "cc");                          \
        mix(r);                                                                                    \
        mix(f);                                                                                    \
    }
LOOP(msc, N3("clz %0,%2") N3("rev %0,%2") N3("rev16 %0,%2") N3("revsh %0,%2") N3("rbit %0,%2")
              N3("sxtab %0,%2,%3,ror #8") N3("uxtah %0,%2,%3,ror #16") N3("sxtab16 %0,%2,%3")
                  N3("uxtb16 %0,%2,ror #8") N3("sxtb16 %0,%2") N3("uxtab16 %0,%2,%3,ror #24")
                      N3("sxtb %0,%2,ror #16") N3("uxtab %0,%2,%3") N3("sxtah %0,%2,%3")
                          N3("pkhbt %0,%2,%3,lsl #5") N3("pkhtb %0,%2,%3,asr #7")
                              N3("pkhtb %0,%2,%3,asr #32") N3("ssat %0,#9,%2")
                                  N3("ssat %0,#17,%2,asr #3") N3("usat %0,#12,%2,lsl #2")
                                      N3("usat %0,#0,%2") N3("qadd %0,%2,%3") N3("qsub %0,%2,%3")
                                          N3("qdadd %0,%2,%3") N3("qdsub %0,%2,%3")
                                              N3("pld [%2]\n dmb ish\n isb"))
LOOP(mlt, N3("smulbb %0,%2,%3") N3("smultb %0,%2,%3") N3("smulbt %0,%2,%3") N3("smultt %0,%2,%3")
              N3("smlabt %0,%2,%3,%0") N3("smlatb %0,%2,%3,%0") N3("smulwb %0,%2,%3")
                  N3("smulwt %0,%2,%3") N3("smlawb %0,%2,%3,%0") N3("smlawt %0,%2,%3,%0")
                      L3("smlalbb %0,%1,%2,%3") L3("smlaltb %0,%1,%2,%3") L3("umaal %0,%1,%2,%3")
                          L3("umlal %0,%1,%2,%3") L3("smlals %0,%1,%2,%3") N3("smmul %0,%2,%3")
                              N3("smmulr %0,%2,%3") N3("smmla %0,%2,%3,%0") N3("smmls %0,%2,%3,%0")
                                  N3("smmlsr %0,%2,%3,%0") N3("mls %0,%2,%3,%0") N3("muls %0,%2,%3")
                                      N3("sdiv %0,%2,%3") N3("udiv %0,%2,%3"))
LOOP(dpf, N3("adds %0,%2,%3,lsr #32") N3("adcs %0,%2,%3,asr #32") N3("sbcs %0,%2,%3,rrx")
              N3("rscs %0,%2,%3,ror #7") N3("movs %0,%2,lsl %3") N3("movs %0,%2,lsr %3")
                  N3("movs %0,%2,asr %3") N3("movs %0,%2,ror %3") N3("ands %0,%2,#0xff000000")
                      N3("teq %2,%3,lsl #4") N3("cmn %2,%3") N3("bics %0,%2,%3")
                          N3("bfi %0,%2,#4,#13") N3("sbfx %0,%2,#9,#14"))
#define RUN                                                                                        \
    msc();                                                                                         \
    mlt();                                                                                         \
    dpf();
#elif defined(__powerpc__)
#define N3(ins)                                                                                    \
    {                                                                                              \
        ul r = c, f, x;                                                                            \
        __asm__ volatile("addc 0,%3,%4\n cmplw 1,%3,%4\n" ins "\n mfcr %1\n mfxer %2"              \
                         : "+b"(r), "=&r"(f), "=&r"(x)                                             \
                         : "b"(a), "b"(b)                                                          \
                         : "cr0", "cr1", "cr5", "xer", "r0", "ctr", "memory");                     \
        mix(r);                                                                                    \
        mix(f & 0xff000f00u);                                                                      \
        mix((x >> 29) & 1);                                                                        \
    }
LOOP(ar,
     N3("addme. %0,%3") N3("subfme. %0,%3") N3("addze. %0,%3") N3("subfze. %0,%3")
         N3("adde. %0,%3,%4") N3("subfe. %0,%3,%4") N3("addc. %0,%3,%4") N3("subfc. %0,%3,%4")
             N3("add. %0,%3,%4") N3("subf. %0,%3,%4") N3("neg. %0,%3") N3("addic. %0,%3,-5")
                 N3("addic %0,%3,77") N3("subfic %0,%3,-9") N3("mulli %0,%3,-300")
                     N3("mulhwu %0,%3,%4\n clrlwi %0,%0,0") N3("mulhw %0,%3,%4\n clrlwi %0,%0,0")
                         N3("mullw %0,%3,%4") N3("mr 0,%3\n cmpwi 0,0,5\n cmplwi 5,0,9\n mr %0,0")
                             N3("mr 0,%3\n add %0,0,%4\n subfic 0,0,3\n add %0,%0,0"))
LOOP(lg,
     N3("srawi. %0,%3,3") N3("srawi %0,%3,31") N3("srawi %0,%3,0") N3("sraw. %0,%3,%4")
         N3("srw. %0,%3,%4") N3("slw. %0,%3,%4") N3("orc. %0,%3,%4") N3("eqv. %0,%3,%4")
             N3("nand. %0,%3,%4") N3("nor %0,%3,%4") N3("andc. %0,%3,%4") N3("cntlzw. %0,%3")
                 N3("extsb. %0,%3") N3("extsh. %0,%3") N3("rlwinm. %0,%3,5,3,20")
                     N3("rlwinm. %0,%3,9,25,6") N3("rlwimi. %0,%3,7,4,19")
                         N3("rlwimi %0,%3,11,28,2") N3("rlwnm. %0,%3,%4,0,31")
                             N3("andi. %0,%3,0xff0f") N3("andis. %0,%3,0x8001") N3("isync\n sync"))
LOOP(crx, N3("cmpw 0,%3,%4\n crand 20,0,5\n crandc 21,1,4\n cror 22,2,5\n crxor 23,0,4")
              N3("cmpw 0,%3,%4\n crnor 20,0,5\n crnand 21,1,4\n creqv 22,2,5\n crorc 23,0,4")
                  N3("mcrf 5,1") N3("mtcrf 0x24,%3") N3("cmpw 5,%3,%4\n mcrf 0,5"))
static u8 mm[64];
LOOP(ld, for (int k = 0; k < 64; k++) mm[k] = rnd(); ul p = (ul)mm; ul r, q = a & 31;
#undef LX
#define LX(ins)                                                                                    \
    {                                                                                              \
        ul r = c, t = q;                                                                           \
        __asm__ volatile(ins                                                                       \
                         : "+b"(r), "+b"(t)                                                        \
                         : "b"(p), "b"(a)                                                          \
                         : "memory", "r0", "r29", "r30", "r31");                                   \
        mix(r);                                                                                    \
        mix(t == q ? t : t - p);                                                                   \
    }
     LX("lwbrx %0,%1,%2") LX("lhbrx %0,%1,%2") LX("lwzx %0,%1,%2") LX("lhax %0,%1,%2")
         LX("lbzux %0,%1,%2") LX("lhaux %0,%1,%2") LX("lwzux %0,%1,%2") LX("stwbrx %3,%1,%2")
             LX("sthbrx %3,%1,%2") LX("stwux %3,%1,%2")
                 LX("stbux %3,%1,%2") for (int k = 0; k < 64; k++) mix(mm[k]);)
#define RUN                                                                                        \
    ar();                                                                                          \
    lg();                                                                                          \
    crx();                                                                                         \
    ld();
#ifdef __powerpc64__
LOOP(d6, N3("mulhd. %0,%3,%4") N3("mulhdu. %0,%3,%4") N3("mulld. %0,%3,%4") N3("sld. %0,%3,%4")
             N3("srd. %0,%3,%4") N3("srad. %0,%3,%4") N3("sradi. %0,%3,5") N3("sradi %0,%3,63")
                 N3("sradi %0,%3,0") N3("rldicl. %0,%3,40,37") N3("rldicr. %0,%3,35,50")
                     N3("rldic. %0,%3,13,40") N3("rldimi. %0,%3,33,9") N3("rldcl. %0,%3,%4,41")
                         N3("rldcr. %0,%3,%4,11") N3("cntlzd. %0,%3") N3("extsw. %0,%3")
                             N3("cmpd 0,%3,%4\n cmpld 5,%3,%4") N3("cmpdi 0,%3,-3\n cmpldi 5,%3,7"))
LOOP(l6, for (int k = 0; k < 64; k++) mm[k] = rnd(); ul p = (ul)mm; ul q = a & 31;
     LX("ldx %0,%1,%2") LX("lwax %0,%1,%2") LX("lwaux %0,%1,%2") LX("ldux %0,%1,%2")
         LX("stdux %3,%1,%2") for (int k = 0; k < 64; k++) mix(mm[k]);)
#define RUN2                                                                                       \
    d6();                                                                                          \
    l6();
#else
LOOP(mw, for (int k = 0; k < 64; k++) mm[k] = rnd(); ul q = 0; ul p = (ul)mm;
     LX("mr 0,31\n mtctr 30\n lmw 29,8(%2)\n add %0,29,30\n subf %0,31,%0\n stmw 30,20(%2)\n mr "
        "31,0\n mfctr 30") for (int k = 0; k < 64; k++) mix(mm[k]);)
#define RUN2 mw();
#endif
#endif
#ifndef RUN2
#define RUN2
#endif
__attribute__((used)) void cmain(void) {
    h = 1;
    RUN RUN2 sys(X, 42, 0, 0);
    for (;;)
        ;
}
