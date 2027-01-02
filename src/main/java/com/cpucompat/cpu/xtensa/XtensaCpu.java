/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.xtensa;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/**
 * 24-bit (non-windowed) integer subset of the Xtensa LX6/LX7 instruction set.
 *
 * <p>Implemented: ADD, SUB, AND, OR, XOR, NEG, ABS, ADDI, ADDMI, MOVI, L32R,
 * L8UI/L16UI/L16SI/L32I, S8I/S16I/S32I, BEQZ/BNEZ/BLTZ/BGEZ, BEQ/BNE/BLT/BGE/
 * BLTU/BGEU, BNONE/BANY/BALL/BNALL, BBC/BBS/BBCI/BBSI, BEQI/BNEI/BLTI/BGEI/
 * BLTUI/BGEUI, ADDX2/4/8, SUBX2/4/8, EXTUI, J, CALL0, JX, CALLX0, RET, NOP, SLLI,
 * SRLI, SRAI, the memory and pipeline barriers and SYSCALL. The 16-bit narrow encodings, windowed CALL4/CALL8/CALL12,
 * RETW/ENTRY, floating point, SIMD and MAC16 are not implemented.
 *
 * <p>System calls use the Linux Xtensa register convention: the number is in
 * a2, the arguments are in a6, a3, a4, a5, a8 and a9, and the result is
 * returned in a2. CALL0 stores the return address in a0.
 */
public final class XtensaCpu extends AbstractCpu {
    private static final int LITBASE = 5;

    private final int[] a = new int[16];
    private int litbase;

    public XtensaCpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.XTENSA;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(a, 0);
        pc = entry & 0xFFFF_FFFFL;
        a[1] = (int) (stackPointer & 0xFFFF_FFFFL);
        litbase = 0;
    }

    @Override
    public long register(int index) {
        return a[index] & 0xFFFF_FFFFL;
    }

    private static int sxi(long value, int bits) {
        int shift = 32 - bits;
        return ((int) value << shift) >> shift;
    }

    private void write(int reg, int value) {
        a[reg] = value;
    }

    private void jumpTo(long target) {
        pc = target & 0xFFFF_FFFFL;
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        long at = pc;
        int b0 = memory.read8(at);
        int op0 = b0 & 0xF;
        if (op0 > 7) {
            throw unsupported(b0, at);
        }
        long insn = b0 | ((long) memory.read8(at + 1) << 8) | ((long) memory.read8(at + 2) << 16);
        long next = at + 3;
        int t = (int) ((insn >>> 4) & 0xF);
        int s = (int) ((insn >>> 8) & 0xF);
        int r = (int) ((insn >>> 12) & 0xF);
        int op1 = (int) ((insn >>> 16) & 0xF);
        int op2 = (int) ((insn >>> 20) & 0xF);
        int imm8 = (int) ((insn >>> 16) & 0xFF);
        int imm12 = (int) ((insn >>> 12) & 0xFFF);
        int m = (int) ((insn >>> 6) & 3);
        int n = (int) ((insn >>> 4) & 3);

        switch (op0) {
            case 0 -> stepRrr(insn, at, next, op1, op2, r, s, t);
            case 1 -> { // L32R
                // The offset is extended with ones: literals always precede the code.
                long base = (at + 3) & ~3L;
                int offset = (int) ((insn >>> 8) & 0xFFFF) | 0xFFFF_0000;
                write(t, (int) memory.read32((base + ((long) offset << 2)) & 0xFFFF_FFFFL));
                jumpTo(next);
            }
            case 2 -> { // RRI8 format
                long base = a[s] & 0xFFFF_FFFFL;
                switch (r) {
                    case 0 -> { // L8UI
                        write(t, (int) memory.read8(base + imm8));
                    }
                    case 1 -> { // L16UI
                        write(t, (int) memory.read16(base + (imm8 << 1)));
                    }
                    case 2 -> { // L32I
                        write(t, (int) memory.read32(base + (imm8 << 2)));
                    }
                    case 4 -> { // S8I
                        memory.write8(base + imm8, a[t]);
                    }
                    case 5 -> { // S16I
                        memory.write16(base + (imm8 << 1), a[t]);
                    }
                    case 6 -> { // S32I
                        memory.write32(base + (imm8 << 2), a[t] & 0xFFFF_FFFFL);
                    }
                    case 9 -> { // L16SI
                        write(t, sxi(memory.read16(base + (imm8 << 1)), 16));
                    }
                    case 10 -> { // MOVI with 12-bit signed immediate (s is its high nibble)
                        int imm12b = (s << 8) | imm8;
                        write(t, sxi(imm12b, 12));
                    }
                    case 12 -> { // ADDI
                        write(t, a[s] + sxi(imm8, 8));
                    }
                    case 13 -> { // ADDMI
                        write(t, a[s] + (sxi(imm8, 8) << 8));
                    }
                    default -> throw unsupported(insn, at);
                }
                jumpTo(next);
            }
            case 5 -> { // CALL0 (n == 0)
                if (n != 0) {
                    throw unsupported(insn, at);
                }
                int offset = (int) ((insn >>> 6) & 0x3FFFF);
                a[0] = (int) next;
                jumpTo((at & ~3L) + 4 + ((long) sxi(offset, 18) << 2));
            }
            case 6 -> { // branches and J
                if (n == 0) { // J, 18-bit byte offset
                    jumpTo(at + 4 + sxi((insn >>> 6) & 0x3FFFF, 18));
                    return;
                }
                if (n == 1) { // BEQZ/BNEZ/BLTZ/BGEZ, 12-bit byte offset
                    long target = at + 4 + sxi(imm12, 12);
                    int value = a[s];
                    boolean take = switch (m) {
                        case 0 -> value == 0;
                        case 1 -> value != 0;
                        case 2 -> value < 0;
                        default -> value >= 0;
                    };
                    jumpTo(take ? target : next);
                    return;
                }
                // BRI8: n == 2 (signed/equal), n == 3 (unsigned)
                int constant = b4const(r, n == 3);
                long target = at + 4 + sxi(imm8, 8);
                boolean take;
                if (n == 2) {
                    take = switch (m) {
                        case 0 -> a[s] == constant;
                        case 1 -> a[s] != constant;
                        case 2 -> a[s] < constant;
                        default -> a[s] >= constant;
                    };
                } else {
                    take = switch (m) {
                        case 2 -> Integer.compareUnsigned(a[s], constant) < 0;  // BLTUI
                        case 3 -> Integer.compareUnsigned(a[s], constant) >= 0; // BGEUI
                        default -> throw unsupported(insn, at); // ENTRY, loops and boolean branches
                    };
                }
                jumpTo(take ? target : next);
            }
            case 7 -> { // BST8 conditional branches
                int offset = imm8;
                long target = at + 4 + sxi(offset, 8);
                boolean take = switch (r) {
                    case 0 -> (a[s] & a[t]) == 0;       // BNONE
                    case 1 -> a[s] == a[t];             // BEQ
                    case 2 -> a[s] < a[t];              // BLT
                    case 3 -> Integer.compareUnsigned(a[s], a[t]) < 0; // BLTU
                    case 4 -> (a[s] & a[t]) == a[t];    // BALL
                    case 5 -> ((a[s] >>> (a[t] & 31)) & 1) == 0;  // BBC
                    case 6, 7 -> ((a[s] >>> (((r & 1) << 4) | t)) & 1) == 0;   // BBCI
                    case 8 -> (a[s] & a[t]) != 0;       // BANY
                    case 9 -> a[s] != a[t];             // BNE
                    case 10 -> a[s] >= a[t];            // BGE
                    case 11 -> Integer.compareUnsigned(a[s], a[t]) >= 0; // BGEU
                    case 12 -> (a[s] & a[t]) != a[t];   // BNALL
                    case 13 -> ((a[s] >>> (a[t] & 31)) & 1) != 0; // BBS
                    default -> ((a[s] >>> (((r & 1) << 4) | t)) & 1) != 0;     // BBSI (14, 15)
                };
                jumpTo(take ? target : next);
            }
            default -> throw unsupported(insn, at);
        }
    }

    private void stepRrr(long insn, long at, long next, int op1, int op2,
                         int r, int s, int t) {
        if (op1 == 0) {
            switch (op2) {
                case 0 -> {
                    if (r == 0 && m(insn) == 2 && n(insn) == 0) { // RET
                        jumpTo(a[s] & 0xFFFF_FFFFL);
                    } else if (r == 0 && m(insn) == 2 && n(insn) == 2) { // JX
                        jumpTo(a[s] & 0xFFFF_FFFFL);
                    } else if (r == 0 && m(insn) == 3 && n(insn) == 0) { // CALLX0
                        int target = a[s];
                        a[0] = (int) next;
                        jumpTo(target & 0xFFFF_FFFFL);
                    } else if (r == 5 && s == 0 && t == 0) { // SYSCALL
                        int number = a[2];
                        long result = syscalls.dispatch(Arch.XTENSA, number & 0xFFFF_FFFFL,
                                a[6] & 0xFFFF_FFFFL, a[3] & 0xFFFF_FFFFL,
                                a[4] & 0xFFFF_FFFFL, a[5] & 0xFFFF_FFFFL,
                                a[8] & 0xFFFF_FFFFL, a[9] & 0xFFFF_FFFFL);
                        write(2, (int) result);
                        jumpTo(next);
                    } else if (r == 2 && s == 0
                            && (t <= 3 || t == 8 || t == 12 || t == 13 || t == 15)) {
                        // ISYNC / RSYNC / ESYNC / DSYNC / EXCW / MEMW / EXTW / NOP
                        jumpTo(next);
                    } else {
                        throw unsupported(insn, at);
                    }
                }
                case 1 -> { write(r, a[s] & a[t]); jumpTo(next); }       // AND
                case 2 -> { write(r, a[s] | a[t]); jumpTo(next); }       // OR
                case 3 -> { write(r, a[s] ^ a[t]); jumpTo(next); }       // XOR
                case 6 -> { // NEG / ABS
                    if (s > 1) {
                        throw unsupported(insn, at);
                    }
                    write(r, s == 0 ? -a[t] : Math.abs(a[t]));
                    jumpTo(next);
                }
                case 8 -> { write(r, a[s] + a[t]); jumpTo(next); }       // ADD
                case 9, 10, 11 -> { // ADDX2 / ADDX4 / ADDX8
                    write(r, (a[s] << (op2 - 8)) + a[t]);
                    jumpTo(next);
                }
                case 12 -> { write(r, a[s] - a[t]); jumpTo(next); }      // SUB
                case 13, 14, 15 -> { // SUBX2 / SUBX4 / SUBX8
                    write(r, (a[s] << (op2 - 12)) - a[t]);
                    jumpTo(next);
                }
                default -> throw unsupported(insn, at);
            }
            return;
        }
        if (op1 == 1) {
            switch (op2) {
                case 0, 1 -> { // SLLI: shift = 32 - sal, sal = (bit20 << 4) | t
                    int sal = (((int) ((insn >>> 20) & 1)) << 4) | t;
                    if (sal == 0) { // a shift by 32 is not encodable
                        throw unsupported(insn, at);
                    }
                    write(r, a[s] << (32 - sal));
                    jumpTo(next);
                }
                case 2, 3 -> { // SRAI: shift = (bit20 << 4) | s
                    int shift = (((int) ((insn >>> 20) & 1)) << 4) | s;
                    write(r, a[t] >> (shift & 31));
                    jumpTo(next);
                }
                case 4 -> { // SRLI
                    write(r, a[t] >>> (s & 31));
                    jumpTo(next);
                }
                default -> throw unsupported(insn, at);
            }
            return;
        }
        if (op1 == 4 || op1 == 5) { // EXTUI: shift = (op1[0] << 4) | s, width = op2 + 1
            write(r, (a[t] >>> (((op1 & 1) << 4) | s)) & ((1 << (op2 + 1)) - 1));
            jumpTo(next);
            return;
        }
        if (op1 == 3) {
            int specialRegister = (r << 4) | s;
            if (op2 == 0 && specialRegister == LITBASE) { // RSR
                write(t, litbase);
                jumpTo(next);
                return;
            }
            if (op2 == 1 && specialRegister == LITBASE && (a[t] & 1) == 0) { // WSR
                litbase = a[t]; // bit 0 would enable LITBASE-relative L32R
                jumpTo(next);
                return;
            }
        }
        throw unsupported(insn, at);
    }

    private static int m(long insn) {
        return (int) ((insn >>> 6) & 3);
    }

    private static int n(long insn) {
        return (int) ((insn >>> 4) & 3);
    }

    private static int b4const(int code, boolean unsigned) {
        if (unsigned) {
            int[] table = {0x8000, 0x10000, 2, 3, 4, 5, 6, 7, 8, 10, 12, 16, 32, 64, 128, 256};
            return table[code & 0xF];
        }
        int[] table = {-1, 1, 2, 3, 4, 5, 6, 7, 8, 10, 12, 16, 32, 64, 128, 256};
        return table[code & 0xF];
    }
}
