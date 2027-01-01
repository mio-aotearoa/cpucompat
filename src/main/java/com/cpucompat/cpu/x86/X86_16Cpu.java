/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.x86;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/**
 * 16-bit x86 interpreter for the flat real-mode subset. It uses the eight
 * 16-bit general registers, 16-bit ModRM addressing, 16-bit stack operations,
 * and {@code int 0x80} system calls with the x86-32 Linux numbering.
 */
public final class X86_16Cpu extends AbstractCpu {
    private static final int AX = 0;
    private static final int CX = 1;
    private static final int DX = 2;
    private static final int BX = 3;
    private static final int SP = 4;
    private static final int BP = 5;
    private static final int SI = 6;
    private static final int DI = 7;
    private static final long MASK16 = 0xFFFFL;

    private final long[] r = new long[8];
    private boolean cf;
    private boolean pf;
    private boolean af;
    private boolean zf;
    private boolean sf;
    private boolean of;

    public X86_16Cpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.X86_16;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(r, 0);
        pc = entry & MASK16;
        r[SP] = stackPointer & MASK16;
        cf = pf = af = zf = sf = of = false;
    }

    @Override
    public long register(int index) {
        return r[index] & MASK16;
    }

    private final class Decoder {
        long pos;

        Decoder(long start) {
            this.pos = start;
        }

        int u8() {
            return memory.read8(pos++);
        }

        int u16() {
            return u8() | (u8() << 8);
        }
    }

    private static final class RM {
        boolean isReg;
        int reg;
        int address;
    }

    private record ModRM(int reg, RM rm) {
    }

    private ModRM decodeModRM(Decoder d) {
        int m = d.u8();
        int mod = m >>> 6;
        int reg = (m >>> 3) & 7;
        int rmLow = m & 7;
        RM rm = new RM();
        if (mod == 3) {
            rm.isReg = true;
            rm.reg = rmLow;
            return new ModRM(reg, rm);
        }
        rm.isReg = false;
        int addr;
        switch (rmLow) {
            case 0 -> addr = (int) (r[BX] + r[SI]);
            case 1 -> addr = (int) (r[BX] + r[DI]);
            case 2 -> addr = (int) (r[BP] + r[SI]);
            case 3 -> addr = (int) (r[BP] + r[DI]);
            case 4 -> addr = (int) r[SI];
            case 5 -> addr = (int) r[DI];
            case 6 -> addr = mod == 0 ? d.u16() : (int) r[BP];
            default -> addr = (int) r[BX];
        }
        if (mod == 0 && rmLow == 6) {
            rm.address = addr & 0xFFFF;
            return new ModRM(reg, rm);
        }
        if (mod == 1) {
            addr += (byte) d.u8();
        } else if (mod == 2) {
            addr += d.u16();
        }
        rm.address = addr & 0xFFFF;
        return new ModRM(reg, rm);
    }

    private long readReg(int reg, int width) {
        return width == 1 ? r[reg] & 0xFF : r[reg] & MASK16;
    }

    private void writeReg(int reg, int width, long value) {
        if (width == 1) {
            r[reg] = (r[reg] & ~0xFFL) | (value & 0xFF);
        } else {
            r[reg] = value & MASK16;
        }
    }

    private long readRM(RM rm, int width) {
        if (rm.isReg) {
            return readReg(rm.reg, width);
        }
        return width == 1 ? memory.read8(rm.address) : memory.read16(rm.address);
    }

    private void writeRM(RM rm, int width, long value) {
        if (rm.isReg) {
            writeReg(rm.reg, width, value);
        } else if (width == 1) {
            memory.write8(rm.address, (int) value);
        } else {
            memory.write16(rm.address, (int) value);
        }
    }

    private void push(long value) {
        r[SP] = (r[SP] - 2) & MASK16;
        memory.write16(r[SP], (int) value);
    }

    private long pop() {
        long value = memory.read16(r[SP]);
        r[SP] = (r[SP] + 2) & MASK16;
        return value;
    }

    private static long signExtend(long value, int bits) {
        int shift = 64 - bits;
        return (value << shift) >> shift;
    }

    private void flags(long result, int width, long a, long b, int kind) {
        int bits = width * 8;
        long mask = bits == 8 ? 0xFFL : 0xFFFFL;
        long sign = 1L << (bits - 1);
        result &= mask;
        a &= mask;
        b &= mask;
        zf = result == 0;
        sf = (result & sign) != 0;
        pf = (Integer.bitCount((int) result & 0xFF) & 1) == 0;
        switch (kind) {
            case 0 -> { // ADD
                cf = bits == 8 ? (a + b) > 0xFF : (a + b) > 0xFFFF;
                of = ((a ^ result) & (b ^ result) & sign) != 0;
            }
            case 2, 7 -> { // SUB, CMP
                cf = a < b;
                of = ((a ^ b) & (a ^ result) & sign) != 0;
            }
            default -> {
                cf = false;
                of = false;
            }
        }
    }

    private long alu(int op, long a, long b, int width) {
        long mask = width == 1 ? 0xFFL : 0xFFFFL;
        long result;
        switch (op) {
            case 0 -> { result = (a + b) & mask; flags(result, width, a, b, 0); }
            case 1 -> { result = (a | b) & mask; flags(result, width, a, b, 1); }
            case 2 -> { // ADC
                long carry = cf ? 1 : 0;
                result = (a + b + carry) & mask;
                cf = width == 1 ? a + b + carry > 0xFF : a + b + carry > 0xFFFF;
                zf = result == 0;
                sf = (result & (1L << (width * 8 - 1))) != 0;
                pf = (Integer.bitCount((int) result & 0xFF) & 1) == 0;
                of = ((a ^ result) & (b ^ result) & (1L << (width * 8 - 1))) != 0;
            }
            case 3 -> { // SBB
                long borrow = cf ? 1 : 0;
                result = (a - b - borrow) & mask;
                cf = a < b + borrow;
                zf = result == 0;
                sf = (result & (1L << (width * 8 - 1))) != 0;
                pf = (Integer.bitCount((int) result & 0xFF) & 1) == 0;
                of = ((a ^ b) & (a ^ result) & (1L << (width * 8 - 1))) != 0;
            }
            case 4 -> { result = (a & b) & mask; flags(result, width, a, b, 1); }
            case 5 -> { result = (a - b) & mask; flags(result, width, a, b, 2); }
            case 6 -> { result = (a ^ b) & mask; flags(result, width, a, b, 1); }
            default -> { result = (a - b) & mask; flags(result, width, a, b, 7); }
        }
        return result;
    }

    private boolean jcc(int code) {
        return switch (code) {
            case 0 -> of;
            case 1 -> !of;
            case 2 -> cf;
            case 3 -> !cf;
            case 4 -> zf;
            case 5 -> !zf;
            case 6 -> cf || zf;
            case 7 -> !cf && !zf;
            case 8 -> sf;
            case 9 -> !sf;
            case 10 -> pf;
            case 11 -> !pf;
            case 12 -> sf != of;
            case 13 -> sf == of;
            case 14 -> zf || sf != of;
            default -> !zf && sf == of;
        };
    }

    private long shift(int op, int width, long value, int count) {
        int bits = width * 8;
        long mask = width == 1 ? 0xFFL : 0xFFFFL;
        int c = count & 31;
        value &= mask;
        if (c == 0) {
            return value;
        }
        long result;
        switch (op) {
            case 0 -> { // ROL
                int s = c % bits;
                result = s == 0 ? value : ((value << s) | (value >>> (bits - s))) & mask;
                cf = (result & 1) != 0;
            }
            case 1 -> { // ROR
                int s = c % bits;
                result = s == 0 ? value : ((value >>> s) | (value << (bits - s))) & mask;
                cf = (result & (1L << (bits - 1))) != 0;
            }
            case 2, 3 -> { // RCL/RCR through carry
                result = value;
                for (int i = 0; i < c; i++) {
                    if (op == 2) {
                        boolean top = (result & (1L << (bits - 1))) != 0;
                        result = ((result << 1) & mask) | (cf ? 1 : 0);
                        cf = top;
                    } else {
                        boolean low = (result & 1) != 0;
                        result = (result >>> 1) | (cf ? (1L << (bits - 1)) : 0);
                        cf = low;
                    }
                }
            }
            case 4, 6 -> { // SHL / SAL
                result = (value << c) & mask;
                cf = ((value >>> (bits - c)) & 1) != 0;
            }
            case 5 -> { // SHR
                result = value >>> c;
                cf = ((value >>> (c - 1)) & 1) != 0;
            }
            default -> { // SAR
                result = (signExtend(value, bits) >> c) & mask;
                cf = ((value >>> (c - 1)) & 1) != 0;
            }
        }
        result &= mask;
        zf = result == 0;
        sf = (result & (1L << (bits - 1))) != 0;
        pf = (Integer.bitCount((int) result & 0xFF) & 1) == 0;
        return result;
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        long at = pc & MASK16;
        Decoder d = new Decoder(at);
        int op = d.u8();
        int width = 2;

        // Legacy ALU block 00..3D.
        if ((op & 0xC0) == 0 && (op & 7) <= 5) {
            int aluOp = op >>> 3;
            int low = op & 7;
            int w = (low & 1) == 0 ? 1 : 2;
            if (low <= 1) {
                ModRM m = decodeModRM(d);
                long result = alu(aluOp, readRM(m.rm, w), readReg(m.reg, w), w);
                if (aluOp != 7) {
                    writeRM(m.rm, w, result);
                }
            } else if (low <= 3) {
                ModRM m = decodeModRM(d);
                long result = alu(aluOp, readReg(m.reg, w), readRM(m.rm, w), w);
                if (aluOp != 7) {
                    writeReg(m.reg, w, result);
                }
            } else if (low == 4) {
                long result = alu(aluOp, readReg(AX, 1), d.u8(), 1);
                if (aluOp != 7) {
                    writeReg(AX, 1, result);
                }
            } else {
                long result = alu(aluOp, readReg(AX, 2), d.u16(), 2);
                if (aluOp != 7) {
                    writeReg(AX, 2, result);
                }
            }
            pc = d.pos & MASK16;
            return;
        }

        if (op >= 0x40 && op <= 0x47) { // INC r16
            int reg = op & 7;
            long v = (r[reg] + 1) & MASK16;
            boolean oldCf = cf;
            flags(v, 2, r[reg], 1, 0);
            cf = oldCf;
            r[reg] = v;
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0x48 && op <= 0x4F) { // DEC r16
            int reg = op & 7;
            long v = (r[reg] - 1) & MASK16;
            boolean oldCf = cf;
            flags(v, 2, r[reg], 1, 2);
            cf = oldCf;
            r[reg] = v;
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0x50 && op <= 0x57) { // PUSH r16
            push(r[op & 7]);
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0x58 && op <= 0x5F) { // POP r16
            r[op & 7] = pop();
            pc = d.pos & MASK16;
            return;
        }
        if (op == 0x68) { // PUSH imm16
            push(d.u16());
            pc = d.pos & MASK16;
            return;
        }
        if (op == 0x6A) { // PUSH imm8
            push(signExtend(d.u8(), 8));
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0x70 && op <= 0x7F) { // Jcc rel8
            long rel = (byte) d.u8();
            pc = (jcc(op & 0xF) ? d.pos + rel : d.pos) & MASK16;
            return;
        }
        if (op >= 0x90 && op <= 0x97) { // XCHG AX, r16
            if (op != 0x90) {
                long t = r[AX];
                r[AX] = r[op & 7];
                r[op & 7] = t;
            }
            pc = d.pos & MASK16;
            return;
        }
        if (op == 0x98) { // CBW
            r[AX] = signExtend(r[AX] & 0xFF, 8) & MASK16;
            pc = d.pos & MASK16;
            return;
        }
        if (op == 0x99) { // CWD
            r[DX] = (r[AX] & 0x8000) != 0 ? 0xFFFF : 0;
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0xB0 && op <= 0xB7) { // MOV r8, imm8
            writeReg(op & 7, 1, d.u8());
            pc = d.pos & MASK16;
            return;
        }
        if (op >= 0xB8 && op <= 0xBF) { // MOV r16, imm16
            writeReg(op & 7, 2, d.u16());
            pc = d.pos & MASK16;
            return;
        }
        switch (op) {
            case 0x80, 0x81, 0x83 -> { // ALU r/m, imm
                int w = op == 0x80 ? 1 : 2;
                ModRM m = decodeModRM(d);
                long imm = op == 0x81 ? d.u16() : signExtend(d.u8(), 8);
                int aluOp = m.reg;
                long result = alu(aluOp, readRM(m.rm, w), imm, w);
                if (aluOp != 7) {
                    writeRM(m.rm, w, result);
                }
            }
            case 0x84, 0x85 -> {
                int w = op == 0x84 ? 1 : 2;
                ModRM m = decodeModRM(d);
                long result = (readRM(m.rm, w) & readReg(m.reg, w)) & (w == 1 ? 0xFFL : MASK16);
                flags(result, w, result, 0, 1);
            }
            case 0x86, 0x87 -> {
                int w = op == 0x86 ? 1 : 2;
                ModRM m = decodeModRM(d);
                long a = readRM(m.rm, w);
                long b = readReg(m.reg, w);
                writeRM(m.rm, w, b);
                writeReg(m.reg, w, a);
            }
            case 0x88, 0x89 -> {
                int w = op == 0x88 ? 1 : 2;
                ModRM m = decodeModRM(d);
                writeRM(m.rm, w, readReg(m.reg, w));
            }
            case 0x8A, 0x8B -> {
                int w = op == 0x8A ? 1 : 2;
                ModRM m = decodeModRM(d);
                writeReg(m.reg, w, readRM(m.rm, w));
            }
            case 0x8D -> { // LEA
                ModRM m = decodeModRM(d);
                writeReg(m.reg, 2, m.rm.address);
            }
            case 0xA8, 0xA9 -> {
                int w = op == 0xA8 ? 1 : 2;
                long imm = w == 1 ? d.u8() : d.u16();
                flags((readReg(AX, w) & imm), w, readReg(AX, w), imm, 1);
            }
            case 0xC0, 0xC1 -> {
                int w = op == 0xC0 ? 1 : 2;
                ModRM m = decodeModRM(d);
                int count = d.u8();
                writeRM(m.rm, w, shift(m.reg, w, readRM(m.rm, w), count));
            }
            case 0xC2 -> {
                long target = pop();
                r[SP] = (r[SP] + d.u16()) & MASK16;
                pc = target & MASK16;
                return;
            }
            case 0xC3 -> {
                pc = pop() & MASK16;
                return;
            }
            case 0xC6, 0xC7 -> {
                int w = op == 0xC6 ? 1 : 2;
                ModRM m = decodeModRM(d);
                long imm = w == 1 ? d.u8() : d.u16();
                writeRM(m.rm, w, imm);
            }
            case 0xCD -> { // INT imm8
                int vector = d.u8();
                if (vector != 0x80) {
                    throw unsupported(op, at);
                }
                long result = syscalls.dispatch(Arch.X86_16, r[AX] & MASK16,
                        r[BX], r[CX], r[DX], r[SI], r[DI], 0);
                r[AX] = result & MASK16;
            }
            case 0xD0, 0xD1, 0xD2, 0xD3 -> {
                int w = (op == 0xD0 || op == 0xD2) ? 1 : 2;
                ModRM m = decodeModRM(d);
                int count = (op == 0xD0 || op == 0xD1) ? 1 : (int) (r[CX] & 0xFF);
                writeRM(m.rm, w, shift(m.reg, w, readRM(m.rm, w), count));
            }
            case 0xE2 -> { // LOOP rel8
                long rel = (byte) d.u8();
                r[CX] = (r[CX] - 1) & MASK16;
                pc = (r[CX] != 0 ? d.pos + rel : d.pos) & MASK16;
                return;
            }
            case 0xE8 -> { // CALL rel16
                long rel = signExtend(d.u16(), 16);
                push(d.pos & MASK16);
                pc = (d.pos + rel) & MASK16;
                return;
            }
            case 0xE9 -> {
                long rel = signExtend(d.u16(), 16);
                pc = (d.pos + rel) & MASK16;
                return;
            }
            case 0xEB -> {
                long rel = (byte) d.u8();
                pc = (d.pos + rel) & MASK16;
                return;
            }
            case 0xF6, 0xF7 -> {
                int w = op == 0xF6 ? 1 : 2;
                ModRM m = decodeModRM(d);
                long value = readRM(m.rm, w);
                long mask = w == 1 ? 0xFFL : MASK16;
                switch (m.reg) {
                    case 0, 1 -> {
                        long imm = w == 1 ? d.u8() : d.u16();
                        flags((value & imm) & mask, w, value, imm, 1);
                    }
                    case 2 -> writeRM(m.rm, w, (~value) & mask);
                    case 3 -> {
                        long result = (-value) & mask;
                        flags(result, w, 0, value, 2);
                        writeRM(m.rm, w, result);
                    }
                    case 4 -> { // MUL
                        long product = (value & mask) * (r[AX] & mask);
                        r[AX] = product & mask;
                        r[DX] = (product >>> (w * 8)) & mask;
                        cf = of = r[DX] != 0;
                    }
                    case 5 -> { // IMUL
                        long product = signExtend(value, w * 8) * signExtend(r[AX] & mask, w * 8);
                        r[AX] = product & mask;
                        r[DX] = (product >> (w * 8)) & mask;
                        long expected = signExtend(r[AX], w * 8);
                        cf = of = product != expected;
                    }
                    case 6 -> { // DIV
                        long numerator = ((r[DX] & mask) << (w * 8)) | (r[AX] & mask);
                        if (value == 0) {
                            throw unsupported(op, at);
                        }
                        r[AX] = (numerator / value) & mask;
                        r[DX] = (numerator % value) & mask;
                    }
                    case 7 -> { // IDIV
                        long numerator = signExtend(((r[DX] & mask) << (w * 8)) | (r[AX] & mask), w * 16);
                        long divisor = signExtend(value, w * 8);
                        if (divisor == 0) {
                            throw unsupported(op, at);
                        }
                        r[AX] = (numerator / divisor) & mask;
                        r[DX] = (numerator % divisor) & mask;
                    }
                    default -> throw unsupported(op, at);
                }
            }
            case 0xFE -> { // INC/DEC r/m8
                ModRM m = decodeModRM(d);
                long value = readRM(m.rm, 1);
                long result;
                if (m.reg == 0) {
                    result = (value + 1) & 0xFF;
                    boolean oldCf = cf;
                    flags(result, 1, value, 1, 0);
                    cf = oldCf;
                } else {
                    result = (value - 1) & 0xFF;
                    boolean oldCf = cf;
                    flags(result, 1, value, 1, 2);
                    cf = oldCf;
                }
                writeRM(m.rm, 1, result);
            }
            case 0xFF -> {
                ModRM m = decodeModRM(d);
                switch (m.reg) {
                    case 0 -> { // INC r/m16
                        long value = readRM(m.rm, 2);
                        long result = (value + 1) & MASK16;
                        boolean oldCf = cf;
                        flags(result, 2, value, 1, 0);
                        cf = oldCf;
                        writeRM(m.rm, 2, result);
                    }
                    case 1 -> { // DEC r/m16
                        long value = readRM(m.rm, 2);
                        long result = (value - 1) & MASK16;
                        boolean oldCf = cf;
                        flags(result, 2, value, 1, 2);
                        cf = oldCf;
                        writeRM(m.rm, 2, result);
                    }
                    case 2 -> { // CALL r/m16
                        long target = readRM(m.rm, 2);
                        push(d.pos & MASK16);
                        pc = target & MASK16;
                        return;
                    }
                    case 4 -> { // JMP r/m16
                        pc = readRM(m.rm, 2) & MASK16;
                        return;
                    }
                    case 6 -> { // PUSH r/m16
                        push(readRM(m.rm, 2));
                    }
                    default -> throw unsupported(op, at);
                }
            }
            default -> throw unsupported(op, at);
        }
        pc = d.pos & MASK16;
    }
}
