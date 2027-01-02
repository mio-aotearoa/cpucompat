/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.pi32v2;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/**
 * pi32v2 integer interpreter for JieLi AC791N (M-VAVE FM-1) ELF32 binaries.
 *
 * <p>Implementing a practical integer subset of the instruction table in
 * tidelands/pi32v2-isa: 16/32/48-bit constants, register moves, add/sub,
 * logic, multiply, shifts, loads/stores (word, halfword, byte, stack forms),
 * compare-and-branch/goto/call/return, push/pop of register ranges, and
 * SYSCALL. Not implemented: the huge DSP/vector/FPU groups, predicated
 * if-blocks, rep loops, parallel pairs, cache/control extras and security
 * state.
 *
 * <p>System calls use r0 as the number/return register and r1, r2, r3 as the
 * first three arguments. System call numbers are the Linux ARM EABI numbers
 * used by the table examples (exit=1, read=3, write=4, exit_group=248).
 */
public final class Pi32V2Cpu extends AbstractCpu {
    private static final int SR_RETS = 3;
    private static final int SR_PSR = 5;
    private static final int SR_SP = 14;
    private static final int SR_PC = 15;

    private final int[] r = new int[16];
    private int sp;
    private int rets;
    private int psr;

    public Pi32V2Cpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.PI32V2;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(r, 0);
        pc = entry & 0xFFFF_FFFFL;
        sp = (int) (stackPointer & 0xFFFF_FFFFL);
        rets = 0;
        psr = 0;
    }

    @Override
    public long register(int index) {
        return r[index] & 0xFFFF_FFFFL;
    }

    public long stackPointer() {
        return sp & 0xFFFF_FFFFL;
    }

    private void write(int reg, int value) {
        r[reg] = value;
    }

    private static int sxi(long value, int bits) {
        int shift = 32 - bits;
        return ((int) value << shift) >> shift;
    }

    private void setAddFlags(int a, int b, int result) {
        boolean n = result < 0;
        boolean z = result == 0;
        boolean c = Integer.compareUnsigned(result, a) < 0;
        boolean v = ((a ^ result) & (b ^ result)) < 0;
        psr = (psr & ~0xF) | (n ? 8 : 0) | (z ? 4 : 0) | (c ? 2 : 0) | (v ? 1 : 0);
    }

    private void setSubFlags(int a, int b, int result) {
        boolean n = result < 0;
        boolean z = result == 0;
        boolean c = Integer.compareUnsigned(a, b) >= 0;
        boolean v = ((a ^ b) & (a ^ result)) < 0;
        psr = (psr & ~0xF) | (n ? 8 : 0) | (z ? 4 : 0) | (c ? 2 : 0) | (v ? 1 : 0);
    }

    /** Writes a logic or multiply result: N and Z follow it, C and V are kept. */
    private void writeLogic(int reg, int value) {
        r[reg] = value;
        setNz(value);
    }

    private void setNz(int value) {
        psr = (psr & ~0xC) | (value < 0 ? 8 : 0) | (value == 0 ? 4 : 0);
    }

    private void setC(boolean value) {
        psr = (psr & ~2) | (value ? 2 : 0);
    }

    // Shift counts of 32 and above act as 32. C receives the last bit shifted out
    // and is kept when the count is 0; V is always kept.

    private int shiftLeft(int value, int count) {
        int n = Math.min(count, 32);
        long shifted = (value & 0xFFFF_FFFFL) << n;
        if (n != 0) {
            setC((shifted & 0x1_0000_0000L) != 0);
        }
        setNz((int) shifted);
        return (int) shifted;
    }

    private int shiftLeftSaturating(int value, int count) {
        long exact = (long) value << Math.min(count, 32);
        int plain = shiftLeft(value, count);
        if (exact == plain) {
            return plain;
        }
        int limit = value < 0 ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        setNz(limit);
        return limit;
    }

    private int shiftRight(int value, int count, boolean arithmetic) {
        int n = Math.min(count, 32);
        long wide = arithmetic ? value : value & 0xFFFF_FFFFL;
        if (n != 0) {
            setC(((wide >> (n - 1)) & 1) != 0);
        }
        int result = (int) (wide >> n);
        setNz(result);
        return result;
    }

    private boolean signedLess() {
        return ((psr >> 3) & 1) != ((psr >> 0) & 1);
    }

    private boolean flagCondition(int code) {
        boolean n = ((psr >> 3) & 1) != 0;
        boolean z = ((psr >> 2) & 1) != 0;
        boolean c = ((psr >> 1) & 1) != 0;
        boolean lt = signedLess();
        return switch (code) {
            case 0 -> z;                      // eq
            case 1 -> !z;                     // ne
            case 2 -> c;                      // cs
            case 3 -> !c;                     // cc
            case 4 -> c && !z;                // hi
            case 5 -> !c || z;                // ls
            case 6 -> !lt;                    // ge
            case 7 -> lt;                     // lt
            case 8 -> !z && !lt;              // gt
            case 9 -> z || lt;                // le
            default -> throw new IllegalStateException();
        };
    }

    private int readSr(int index) {
        return switch (index) {
            case SR_RETS -> rets;
            case SR_PSR -> psr;
            case SR_SP -> sp;
            case SR_PC -> (int) pc;
            default -> throw new CpuException("unsupported pi32v2 special register " + index);
        };
    }

    private void writeSr(int index, int value) {
        switch (index) {
            case SR_RETS -> rets = value & 0x07FF_FFFE; // hardware keeps bits 26..1
            case SR_PSR -> psr = value;
            case SR_SP -> sp = value;
            default -> throw new CpuException("unsupported pi32v2 special register " + index);
        }
    }

    private static int modImm(int raw) {
        raw &= 0xFFF;
        if ((raw >> 10) == 0) {
            int xy = raw & 0xFF;
            return switch ((raw >> 8) & 3) {
                case 0 -> xy;
                case 1 -> xy * 0x0001_0001;
                case 2 -> xy * 0x0100_0100;
                default -> xy * 0x0101_0101;
            };
        }
        int rot = (raw >> 7) & 0x1F;
        int b = 0x80 | (raw & 0x7F);
        return Integer.rotateRight(b, rot);
    }

    private int[] regList(int code) {
        int hi = code < 4 ? 3 : code;
        int lo = code < 4 ? code : 4;
        int[] list = new int[hi - lo + 1];
        for (int i = 0; i < list.length; i++) {
            list[i] = lo + i;
        }
        return list;
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        long at = pc & 0xFFFF_FFFFL;
        int w0 = memory.read16(at);
        boolean wide = (w0 & 0xC000) == 0xC000;
        boolean longInsn = (w0 & 0xFF80) == 0xFF80;
        int length;
        if (longInsn) {
            length = 6;
        } else if (wide) {
            length = 4;
        } else {
            length = 2;
        }
        long next = (at + length) & 0xFFFF_FFFFL;
        boolean taken = false;
        long target = next;

        if (length == 2) {
            // Exact 16-bit opcodes first.
            if (w0 == 0x0000) { // nop
                // no effect
            } else if (w0 == 0x0021) { // syscall
                long result = syscalls.dispatch(Arch.PI32V2, r[0] & 0xFFFF_FFFFL,
                        r[1] & 0xFFFF_FFFFL, r[2] & 0xFFFF_FFFFL, r[3] & 0xFFFF_FFFFL,
                        r[4] & 0xFFFF_FFFFL, 0, 0);
                write(0, (int) result);
            } else if (w0 == 0x0080) { // rts
                target = rets & 0xFFFF_FFFFL;
                taken = true;
            } else if ((w0 & 0xFFF0) == 0x00C0) { // call r
                rets = (int) next;
                target = r[w0 & 15] & 0xFFFF_FFFFL;
                taken = true;
            } else if ((w0 & 0xFFF0) == 0x00D0) { // goto r
                target = r[w0 & 15] & 0xFFFF_FFFFL;
                taken = true;
            } else if (w0 == 0x0400) { // pc = [sp++]
                target = memory.read32(sp & 0xFFFF_FFFFL);
                sp += 4;
                taken = true;
            } else if (w0 == 0x0410) { // [--sp] = rets
                sp -= 4;
                memory.write32(sp & 0xFFFF_FFFFL, rets);
            } else if ((w0 & 0xFFF0) == 0x0440) { // pop.rl
                for (int reg : regList(w0 & 15)) {
                    r[reg] = (int) memory.read32(sp & 0xFFFF_FFFFL);
                    sp += 4;
                }
            } else if ((w0 & 0xFFF0) == 0x0460) { // push.rl
                int[] list = regList(w0 & 15);
                sp -= 4 * list.length;
                for (int i = 0; i < list.length; i++) {
                    memory.write32((sp + 4 * i) & 0xFFFF_FFFFL, r[list[i]]);
                }
            } else if ((w0 & 0xFFF1) == 0x1480) { // li.zero_pair
                int pair = (w0 >> 1) & 7;
                r[2 * pair] = 0;
                r[2 * pair + 1] = 0;
            } else if ((w0 & 0xFFF8) == 0x14C0) { // li.zero_hi
                r[8 + (w0 & 7)] = 0;
            } else if ((w0 & 0xFF00) == 0x1600) { // mov.rr
                write(w0 & 15, r[(w0 >> 4) & 15]);
            } else if ((w0 & 0xE0C0) == 0x2040) { // li.u8
                int n = (((w0 >> 3) & 7) << 5) | ((w0 >> 8) & 0x1F);
                write(w0 & 7, n);
            } else if ((w0 & 0xE0F8) == 0x2010) { // li.neg5
                write(w0 & 7, ((w0 >> 8) & 0x1F) - 32);
            } else if ((w0 & 0xE0D0) == 0x2000) { // ld.w.sp
                int off = ((((w0 >> 5) & 1) << 5) | ((w0 >> 8) & 0x1F)) * 4;
                write(w0 & 15, (int) memory.read32((sp + off) & 0xFFFF_FFFFL));
            } else if ((w0 & 0xFF00) == 0x1800) { // add.rr
                int d = w0 & 15;
                int s = (w0 >> 4) & 15;
                int result = r[d] + r[s];
                setAddFlags(r[d], r[s], result);
                r[d] = result;
            } else if ((w0 & 0xFF00) == 0x1B00) { // mul.rr
                writeLogic(w0 & 15, r[w0 & 15] * r[(w0 >> 4) & 15]);
            } else if ((w0 & 0xFE00) == 0x1C00) { // add.rrr
                int d = w0 & 7;
                int a = (w0 >> 4) & 7;
                int b = (((w0 >> 7) & 3) << 1) | ((w0 >> 3) & 1);
                int result = r[a] + r[b];
                setAddFlags(r[a], r[b], result);
                r[d] = result;
            } else if ((w0 & 0xFE00) == 0x1E00) { // sub.rrr
                int d = w0 & 7;
                int a = (w0 >> 4) & 7;
                int b = (((w0 >> 7) & 3) << 1) | ((w0 >> 3) & 1);
                int result = r[a] - r[b];
                setSubFlags(r[a], r[b], result);
                r[d] = result;
            } else if ((w0 & 0xFF88) == 0x1980) { // and.rr
                int d = w0 & 7;
                writeLogic(d, r[d] & r[(w0 >> 4) & 7]);
            } else if ((w0 & 0xFF88) == 0x1900) { // or.rr
                int d = w0 & 7;
                writeLogic(d, r[d] | r[(w0 >> 4) & 7]);
            } else if ((w0 & 0xFF88) == 0x1908) { // xor.rr
                int d = w0 & 7;
                writeLogic(d, r[d] ^ r[(w0 >> 4) & 7]);
            } else if ((w0 & 0xFF88) == 0x1A00) { // lsl.rr
                int d = w0 & 7;
                write(d, shiftLeft(r[d], r[(w0 >> 4) & 7] & 0xFF));
            } else if ((w0 & 0xFF88) == 0x1A80) { // lsr.rr
                int d = w0 & 7;
                write(d, shiftRight(r[d], r[(w0 >> 4) & 7] & 0xFF, false));
            } else if ((w0 & 0xFF88) == 0x1A08) { // shl3.rr, saturating
                int d = w0 & 7;
                write(d, shiftLeftSaturating(r[d], r[(w0 >> 4) & 7] & 0xFF));
            } else if ((w0 & 0xFF88) == 0x1A88) { // asr.rr
                int d = w0 & 7;
                write(d, shiftRight(r[d], r[(w0 >> 4) & 7] & 0xFF, true));
            } else if ((w0 & 0xE088) == 0xA000) { // lsl.rri
                int d = w0 & 7;
                int s = (w0 >> 4) & 7;
                int n = (w0 >> 8) & 0x1F;
                write(d, shiftLeft(r[s], n == 0 ? 32 : n));
            } else if ((w0 & 0xE088) == 0xA080) { // lsr.rri
                int d = w0 & 7;
                int s = (w0 >> 4) & 7;
                int n = (w0 >> 8) & 0x1F;
                write(d, shiftRight(r[s], n == 0 ? 32 : n, false));
            } else if ((w0 & 0xE088) == 0xA088) { // asr.rri
                int d = w0 & 7;
                int s = (w0 >> 4) & 7;
                int n = (w0 >> 8) & 0x1F;
                write(d, shiftRight(r[s], n == 0 ? 32 : n, true));
            } else if ((w0 & 0xE088) == 0x8008) { // add.rri
                int d = w0 & 7;
                int s = (w0 >> 4) & 7;
                int n = (w0 >> 8) & 0x1F;
                int result = r[s] + n;
                setAddFlags(r[s], n, result);
                r[d] = result;
            } else if ((w0 & 0xE01F) == 0x8002) { // add.sp_i
                int raw = ((((w0 >> 5) & 7) << 5) | ((w0 >> 8) & 0x1F)) & 0xFF;
                sp += sxi(raw, 8) * 4;
            } else if ((w0 & 0xE098) == 0x8088) { // add.r_sp_i
                int n = ((((w0 >> 5) & 3) << 5) | ((w0 >> 8) & 0x1F)) & 0x7F;
                write(w0 & 7, sp + n);
            } else if ((w0 & 0xE08F) == 0x8001) { // call.s
                int raw = ((((w0 >> 4) & 7) << 5) | ((w0 >> 8) & 0x1F)) & 0xFF;
                rets = (int) next;
                target = next + sxi(raw, 8) * 2L;
                taken = true;
            } else if ((w0 & 0xE00C) == 0x8004) { // goto.s
                int raw = ((((w0 >> 1) & 3) << 9) | (((w0 >> 4) & 0xF) << 5)
                        | ((w0 >> 8) & 0x1F)) & 0x7FF;
                target = next + sxi(raw, 11) * 2L;
                taken = true;
            } else if ((w0 & 0xE088) == 0x4000) { // beqz
                int raw = ((((w0 >> 4) & 7) << 5) | ((w0 >> 8) & 0x1F)) & 0xFF;
                if (r[w0 & 7] == 0) {
                    target = next + sxi(raw, 8) * 2L;
                    taken = true;
                }
            } else if ((w0 & 0xE088) == 0x4080) { // bnez
                int raw = ((((w0 >> 4) & 7) << 5) | ((w0 >> 8) & 0x1F)) & 0xFF;
                if (r[w0 & 7] != 0) {
                    target = next + sxi(raw, 8) * 2L;
                    taken = true;
                }
            } else if ((w0 & 0xE088) == 0x6000) { // ld.w
                int off = sxi((w0 >> 8) & 0x1F, 5) * 4;
                int b = (w0 >> 4) & 7;
                write(w0 & 7, (int) memory.read32((r[b] + off) & 0xFFFF_FFFFL));
            } else if ((w0 & 0xE088) == 0x6080) { // st.w
                int off = sxi((w0 >> 8) & 0x1F, 5) * 4;
                int b = (w0 >> 4) & 7;
                memory.write32((r[b] + off) & 0xFFFF_FFFFL, r[w0 & 7]);
            } else if ((w0 & 0xE088) == 0x4008) { // ld.bu
                int off = sxi((w0 >> 8) & 0x1F, 5);
                int b = (w0 >> 4) & 7;
                write(w0 & 7, memory.read8((r[b] + off) & 0xFFFF_FFFFL));
            } else if ((w0 & 0xE088) == 0x4088) { // st.b
                int off = sxi((w0 >> 8) & 0x1F, 5);
                int b = (w0 >> 4) & 7;
                memory.write8((r[b] + off) & 0xFFFF_FFFFL, r[w0 & 7]);
            } else if ((w0 & 0xE088) == 0x6008) { // ld.hu
                int off = sxi((w0 >> 8) & 0x1F, 5) * 2;
                int b = (w0 >> 4) & 7;
                write(w0 & 7, memory.read16((r[b] + off) & 0xFFFF_FFFFL));
            } else if ((w0 & 0xE088) == 0x6088) { // st.h
                int off = sxi((w0 >> 8) & 0x1F, 5) * 2;
                int b = (w0 >> 4) & 7;
                memory.write16((r[b] + off) & 0xFFFF_FFFFL, r[w0 & 7]);
            } else {
                throw unsupported(w0, at);
            }
        } else if (length == 4) {
            int w1 = memory.read16(at + 2);
            if (w0 == 0xE060) { // li.modimm
                write((w1 >> 12) & 15, modImm(w1 & 0xFFF));
            } else if ((w0 & 0xFFF0) == 0xE040) { // li.s16
                write(w0 & 15, sxi(w1, 16));
            } else if (w0 == 0xE064) { // mov.r_sr / mov.sr_r
                int reg = (w1 >> 12) & 15;
                int sr = (w1 >> 8) & 15;
                if ((w1 & 0x80) == 0) {
                    write(reg, readSr(sr));
                } else {
                    writeSr(sr, r[reg]);
                }
            } else if (w0 == 0xE9D4) { // ld.w.sp.l / st.w.sp.l
                int reg = (w1 >> 12) & 15;
                int off = ((w1 >> 2) & 0x3FF) * 4;
                if ((w1 & 1) == 0) {
                    write(reg, (int) memory.read32((sp + off) & 0xFFFF_FFFFL));
                } else {
                    memory.write32((sp + off) & 0xFFFF_FFFFL, r[reg]);
                }
            } else if ((w0 & 0xFFC0) == 0xEA80 || (w0 & 0xFFC0) == 0xEAC0) { // call.l / goto.l
                int p = w0 & 0x3F;
                int raw = (p << 16) | w1;
                if ((w0 & 0xFFC0) == 0xEA80) {
                    rets = (int) next;
                }
                target = next + sxi(raw, 22) * 2L;
                taken = true;
            } else if ((w0 & 0xFFF0) == 0xE800 || (w0 & 0xFFF0) == 0xE880
                    || (w0 & 0xFFF0) == 0xE900 || (w0 & 0xFFF0) == 0xE980
                    || (w0 & 0xFFF0) == 0xEC00 || (w0 & 0xFFF0) == 0xEC80
                    || (w0 & 0xFFF0) == 0xED00 || (w0 & 0xFFF0) == 0xED80) {
                int s = w0 & 15;
                int reg = (w1 >> 12) & 15;
                int raw = w1 & 0x1FF;
                int a = r[reg];
                int b = r[s];
                boolean take;
                if ((w0 & 0xFFF0) == 0xE800) {
                    take = a == b;
                } else if ((w0 & 0xFFF0) == 0xE880) {
                    take = a != b;
                } else if ((w0 & 0xFFF0) == 0xE900) {
                    take = Integer.compareUnsigned(a, b) >= 0;
                } else if ((w0 & 0xFFF0) == 0xE980) {
                    take = Integer.compareUnsigned(a, b) < 0;
                } else if ((w0 & 0xFFF0) == 0xEC00) {
                    take = Integer.compareUnsigned(a, b) > 0;
                } else if ((w0 & 0xFFF0) == 0xEC80) {
                    take = Integer.compareUnsigned(a, b) <= 0;
                } else if ((w0 & 0xFFF0) == 0xED00) {
                    take = a >= b;
                } else {
                    take = a < b;
                }
                if (take) {
                    target = next + sxi(raw, 9) * 2L;
                    taken = true;
                }
            } else {
                int flagCode = flagBranchCode(w0);
                if (flagCode >= 0) {
                    int raw = w1;
                    if (flagCondition(flagCode)) {
                        target = next + sxi(raw, 16) * 2L;
                        taken = true;
                    }
                } else {
                    throw unsupported(((long) w0 << 16) | w1, at);
                }
            }
        } else { // 48-bit
            int w1 = memory.read16(at + 2);
            int w2 = memory.read16(at + 4);
            if ((w0 & 0xFFF0) == 0xFFC0) { // li.u32
                write(w0 & 15, (w2 << 16) | w1);
            } else {
                throw unsupported(((long) w0 << 32) | ((long) w1 << 16) | w2, at);
            }
        }

        pc = (taken ? target : next) & 0xFFFF_FFFFL;
    }

    private static int flagBranchCode(int w0) {
        return switch (w0) {
            case 0xE840 -> 0; // eq
            case 0xE8C0 -> 1; // ne
            case 0xE940 -> 2; // cs
            case 0xE9C0 -> 3; // cc
            case 0xEC40 -> 4; // hi
            case 0xECC0 -> 5; // ls
            case 0xED40 -> 6; // ge
            case 0xEDC0 -> 7; // lt
            case 0xEE40 -> 8; // gt
            case 0xEEC0 -> 9; // le
            default -> -1;
        };
    }
}
