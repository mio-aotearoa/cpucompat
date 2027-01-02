/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.arm;

import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.InstructionCache;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.ExplodeLoop;

/**
 * ARMv7 A32 (ARM state) integer interpreter. It covers the integer arithmetic,
 * multiply, move-wide, load/store, load/store multiple and branch instructions
 * emitted by C compilers. Thumb, floating point, NEON, atomics and system
 * registers are not implemented.
 */
public final class ArmCpu extends AbstractCpu {
    private static final long MASK = 0xFFFF_FFFFL;
    private static final int SP = 13;
    private static final int LR = 14;
    private static final int PC = 15;

    private static final int KIND_CACHE_SIZE = 16384;
    private static final int K_SLOW = 0;
    private static final int K_BRANCH = 1;
    private static final int K_MOVEWIDE = 2;
    private static final int K_DATAPROC = 3;
    private static final int K_MULTIPLY = 4;
    private static final int K_BITFIELD = 5;
    private static final int K_EXTEND = 6;
    private static final int K_LOADSTORE = 7;
    private static final int K_LOADSTOREHALF = 8;
    private static final int K_BLOCK = 9;
    private static final int K_SVC = 10;
    private static final int K_MISC = 11;
    private static final int K_NOP = 12;

    private final long[] r = new long[16];
    private final InstructionCache insnCache = new InstructionCache();
    private final long[] kindPc = new long[KIND_CACHE_SIZE];
    private final long[] kindVersion = new long[KIND_CACHE_SIZE];
    private final int[] kindWord = new int[KIND_CACHE_SIZE];
    private final byte[] kindCode = new byte[KIND_CACHE_SIZE];
    private boolean n;
    private boolean z;
    private boolean c;
    private boolean v;
    private boolean shifterCarry;

    public ArmCpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.ARM32;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(r, 0);
        java.util.Arrays.fill(kindPc, Long.MIN_VALUE);
        pc = entry & MASK;
        r[SP] = stackPointer & MASK;
        n = z = c = v = false;
    }

    @Override
    public long register(int index) {
        return r[index];
    }

    private long readReg(int reg, long at) {
        if (reg == PC) {
            return (at + 8) & MASK;
        }
        return r[reg] & MASK;
    }

    @TruffleBoundary
    private static CpuException thumbUnsupported(long target, long at) {
        return new CpuException("Thumb state is not supported (branch to 0x"
                + Long.toHexString(target) + " at 0x" + Long.toHexString(at) + ")");
    }

    private void writeReg(int reg, long value, long at) {
        value &= MASK;
        if (reg == PC) {
            if ((value & 1) != 0) { // writes to PC interwork on ARMv7
                throw thumbUnsupported(value, at);
            }
            pc = value & ~3L;
        } else {
            r[reg] = value;
        }
    }

    private boolean condition(int cond) {
        if (cond == 15) {
            return true;
        }
        boolean base = switch (cond >>> 1) {
            case 0 -> z;
            case 1 -> c;
            case 2 -> n;
            case 3 -> v;
            case 4 -> c && !z;
            case 5 -> n == v;
            case 6 -> n == v && !z;
            default -> true;
        };
        return (cond & 1) != 0 ? !base : base;
    }

    private static long rotateRight(long value, int amount) {
        int a = amount & 31;
        if (a == 0) {
            return value & MASK;
        }
        return ((value >>> a) | (value << (32 - a))) & MASK;
    }

    /** Decodes the barrel-shifted operand 2 of a data processing instruction. */
    private long operand2(long insn, long at, boolean immediate) {
        if (immediate) {
            int imm = (int) (insn & 0xFF);
            int rot = (int) ((insn >>> 8) & 0xF) * 2;
            long value = rotateRight(imm, rot);
            shifterCarry = rot == 0 ? c : ((value >>> 31) & 1) != 0;
            return value;
        }
        int rm = (int) (insn & 0xF);
        int type = (int) ((insn >>> 5) & 3);
        long value = readReg(rm, at);
        boolean registerShift = ((insn >>> 4) & 1) != 0;
        int amount;
        boolean noShift = false;
        if (registerShift) {
            int rs = (int) ((insn >>> 8) & 0xF);
            amount = (int) (readReg(rs, at) & 0xFF);
            if (amount == 0) {
                noShift = true;
            }
        } else {
            amount = (int) ((insn >>> 7) & 0x1F);
            if (amount == 0) {
                if (type == 0) {
                    noShift = true;
                } else if (type == 1 || type == 2) {
                    amount = 32;
                } else { // RRX
                    long result = (value >>> 1) | (c ? 0x8000_0000L : 0);
                    shifterCarry = (value & 1) != 0;
                    return result & MASK;
                }
            }
        }
        if (noShift) {
            shifterCarry = c;
            return value;
        }
        switch (type) {
            case 0 -> { // LSL
                if (amount < 32) {
                    shifterCarry = ((value >>> (32 - amount)) & 1) != 0;
                    return (value << amount) & MASK;
                }
                shifterCarry = amount == 32 && (value & 1) != 0;
                return 0;
            }
            case 1 -> { // LSR
                if (amount < 32) {
                    shifterCarry = ((value >>> (amount - 1)) & 1) != 0;
                    return value >>> amount;
                }
                shifterCarry = amount == 32 && ((value >>> 31) & 1) != 0;
                return 0;
            }
            case 2 -> { // ASR
                long signedValue = sx(value, 32);
                if (amount < 32) {
                    shifterCarry = ((value >>> (amount - 1)) & 1) != 0;
                    return (signedValue >> amount) & MASK;
                }
                shifterCarry = signedValue < 0;
                return signedValue < 0 ? MASK : 0;
            }
            default -> { // ROR
                int rot = amount & 31;
                if (rot == 0) {
                    shifterCarry = (value & 0x8000_0000L) != 0;
                    return value;
                }
                shifterCarry = ((value >>> (rot - 1)) & 1) != 0;
                return ((value >>> rot) | (value << (32 - rot))) & MASK;
            }
        }
    }

    private void setLogicalFlags(long result) {
        n = (result & 0x8000_0000L) != 0;
        z = result == 0;
        c = shifterCarry;
    }

    private void setNZ(long result) {
        n = (result & 0x8000_0000L) != 0;
        z = result == 0;
    }

    private static int classify(long insn) {
        if ((insn >>> 28) == 15) { // unconditional space
            boolean preload = (insn & 0xFD70_F000L) == 0xF550_F000L   // PLD / PLI immediate
                    || (insn & 0xFD70_F010L) == 0xF750_F000L          // PLD / PLI register
                    || (insn & 0xFF70_F000L) == 0xF450_F000L;
            boolean barrier = (insn & 0xFFFF_FF00L) == 0xF57F_F000L;  // DMB / DSB / ISB / CLREX
            return preload || barrier ? K_NOP : K_SLOW;
        }
        if ((insn & 0x0FFF_FF00L) == 0x0320_F000L) {
            return K_NOP; // NOP and other hints
        }
        if (isMisc(insn)) {
            return K_MISC;
        }
        if ((insn & 0x0E00_0000L) == 0x0A00_0000L) {
            return K_BRANCH;
        }
        long branchMask = insn & 0x0FFF_FFF0L;
        if (branchMask == 0x012F_FF10L || branchMask == 0x012F_FF30L || branchMask == 0x012F_FF20L) {
            return K_BRANCH;
        }
        long code = insn & 0x0FF0_0000L;
        if (code == 0x0300_0000L || code == 0x0340_0000L) {
            return K_MOVEWIDE;
        }
        if ((insn & 0x0C00_0000L) == 0 && (insn & 0x0E00_0090L) != 0x0000_0090L) {
            // TST/TEQ/CMP/CMN without S encode MRS, MSR, BKPT and similar instructions.
            return (insn & 0x0190_0000L) == 0x0100_0000L ? K_SLOW : K_DATAPROC;
        }
        long divideKey = insn & 0x0FF0_F0F0L;
        if (divideKey == 0x0730_F010L || divideKey == 0x0710_F010L
                || (insn & 0x0FF0_00F0L) == 0x0060_0090L
                || (insn & 0x0FC0_00F0L) == 0x0000_0090L
                || (insn & 0x0F80_00F0L) == 0x0080_0090L) {
            return K_MULTIPLY;
        }
        long bitKey = insn & 0x0FE0_0000L;
        if (bitKey == 0x07A0_0000L || bitKey == 0x07C0_0000L || bitKey == 0x07E0_0000L) {
            int op = (int) ((insn >>> 21) & 0xF);
            long fixed = (insn >>> 4) & 7;
            if ((op == 13 || op == 14 || op == 15) && (op == 14 ? fixed == 1 : fixed == 5)) {
                return K_BITFIELD;
            }
        }
        long extKey = insn & 0x0FFF_00F0L;
        if (extKey == 0x06AF_0070L || extKey == 0x06EF_0070L
                || extKey == 0x06BF_0070L || extKey == 0x06FF_0070L) {
            return K_EXTEND;
        }
        if ((insn & 0x0C00_0000L) == 0x0400_0000L) {
            return K_LOADSTORE;
        }
        if ((insn & 0x0E00_0090L) == 0x0000_0090L
                && (((insn >>> 6) & 1) != 0 || ((insn >>> 5) & 1) != 0)) {
            return K_LOADSTOREHALF;
        }
        if ((insn & 0x0E00_0000L) == 0x0800_0000L) {
            return K_BLOCK;
        }
        if ((insn & 0x0F00_0000L) == 0x0F00_0000L) {
            return K_SVC;
        }
        return K_SLOW;
    }

    @Override
    public void step() {
        long at = pc & MASK;
        long version = memory.codeVersion(at);
        long insn;
        int kind;
        if (version >= 0) {
            int slot = (int) (at >>> 2) & (KIND_CACHE_SIZE - 1);
            if (kindPc[slot] == at && kindVersion[slot] == version) {
                insn = kindWord[slot] & MASK;
                kind = kindCode[slot] & 0xFF;
            } else {
                insn = insnCache.fetch32(memory, at);
                kind = classify(insn);
                kindPc[slot] = at;
                kindVersion[slot] = version;
                kindWord[slot] = (int) insn;
                kindCode[slot] = (byte) kind;
            }
        } else {
            insn = memory.read32(at);
            kind = classify(insn);
        }
        execute(kind, at, insn);
    }

    @Override
    public long pcMask() {
        return MASK;
    }

    @Override
    public boolean supportsRegions() {
        return true;
    }

    @Override
    public RegionInstruction decodeForRegion(long at) {
        long insn = memory.read32(at);
        int kind = classify(insn);
        int high = (int) ((insn >>> 16) & 0xF);
        int low = (int) ((insn >>> 12) & 0xF);
        boolean load = (insn & 0x0010_0000L) != 0;
        boolean branch;
        boolean store = false;
        switch (kind) {
            case K_SVC, K_SLOW -> {
                return null;
            }
            case K_BRANCH -> branch = true;
            case K_BLOCK -> {
                branch = (insn & 0x8000) != 0 || high == PC;
                store = !load;
            }
            case K_LOADSTORE, K_LOADSTOREHALF -> {
                boolean writeback = (insn & 0x0120_0000L) != 0x0100_0000L;
                branch = low >= LR || (high == PC && writeback); // LDRD also loads Rt + 1
                store = !load; // includes LDRD
            }
            case K_MULTIPLY, K_MISC -> branch = high == PC || low == PC;
            default -> branch = low == PC;
        }
        int traits = (branch ? RegionInstruction.BRANCH : 0) | (store ? RegionInstruction.STORE : 0);
        return new RegionInstruction.Word(at, (at + 4) & MASK, traits, insn);
    }

    @Override
    public void executeInRegion(RegionInstruction instruction) {
        long insn = ((RegionInstruction.Word) instruction).word;
        execute(classify(insn), instruction.address, insn);
    }

    private void execute(int kind, long at, long insn) {
        pc = (at + 4) & MASK;
        int cond = (int) ((insn >>> 28) & 0xF);
        if (!condition(cond)) {
            return;
        }
        switch (kind) {
            case K_BRANCH -> execBranch(insn, at);
            case K_MOVEWIDE -> execMoveWide(insn, at);
            case K_DATAPROC -> execDataProcessing(insn, at);
            case K_MULTIPLY -> execMultiply(insn, at);
            case K_BITFIELD -> execBitField(insn, at);
            case K_EXTEND -> execExtend(insn, at);
            case K_LOADSTORE -> execLoadStore(insn, at);
            case K_LOADSTOREHALF -> execLoadStoreHalf(insn, at);
            case K_BLOCK -> execBlockTransfer(insn, at);
            case K_SVC -> execSvc(insn, at);
            case K_MISC -> execMisc(insn, at);
            case K_NOP -> { }
            default -> throw unsupported(insn, at);
        }
    }

    private boolean execBranch(long insn, long at) {
        if ((insn & 0x0E00_0000L) == 0x0A00_0000L) {
            boolean link = ((insn >>> 24) & 1) != 0;
            long offset = sx(insn & 0x00FF_FFFFL, 24) << 2;
            long target = (at + 8 + offset) & MASK;
            if (link) {
                r[LR] = (at + 4) & MASK;
            }
            pc = target & ~3L;
            return true;
        }
        long mask = insn & 0x0FFF_FFF0L;
        if (mask == 0x012F_FF10L || mask == 0x012F_FF30L) { // BX / BLX
            int rm = (int) (insn & 0xF);
            long target = readReg(rm, at);
            if ((target & 1) != 0) {
                throw new CpuException("Thumb state is not supported (BX/BLX target 0x"
                        + Long.toHexString(target) + ")");
            }
            if (mask == 0x012F_FF30L) {
                r[LR] = (at + 4) & MASK;
            }
            pc = target & ~3L;
            return true;
        }
        long bx = insn & 0x0FFF_FFF0L;
        if (bx == 0x012F_FF20L) { // BXJ
            throw new CpuException("BXJ is not supported");
        }
        return false;
    }

    private boolean execDataProcessing(long insn, long at) {
        if ((insn & 0x0C00_0000L) != 0x0000_0000L) {
            return false;
        }
        // Multiply, extra load/store and swap encodings share the 000 space
        // with data processing when bit 25 is zero.
        if ((insn & 0x0E00_0090L) == 0x0000_0090L) {
            return false;
        }
        int opcode = (int) ((insn >>> 21) & 0xF);
        boolean s = ((insn >>> 20) & 1) != 0;
        int rn = (int) ((insn >>> 16) & 0xF);
        int rd = (int) ((insn >>> 12) & 0xF);
        boolean immediate = ((insn >>> 25) & 1) != 0;
        long b = operand2(insn, at, immediate);
        long a = readReg(rn, at);
        long result;
        boolean write = true;
        boolean arithmetic = false;
        boolean carryOut = c;
        boolean overflow = v;
        switch (opcode) {
            case 0 -> { // AND
                result = a & b;
            }
            case 1 -> { // EOR
                result = a ^ b;
            }
            case 2 -> { // SUB
                result = (a - b) & MASK;
                carryOut = a >= b;
                overflow = (((a ^ b) & (a ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 3 -> { // RSB
                result = (b - a) & MASK;
                carryOut = b >= a;
                overflow = (((b ^ a) & (b ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 4 -> { // ADD
                long sum = a + b;
                result = sum & MASK;
                carryOut = sum > MASK;
                overflow = (((~(a ^ b)) & (a ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 5 -> { // ADC
                long carryIn = c ? 1 : 0;
                long sum = a + b + carryIn;
                result = sum & MASK;
                carryOut = sum > MASK;
                overflow = (((~(a ^ b)) & (a ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 6 -> { // SBC
                long borrow = c ? 0 : 1;
                long diff = a - b - borrow;
                result = diff & MASK;
                carryOut = diff >= 0;
                overflow = (((a ^ b) & (a ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 7 -> { // RSC
                long borrow = c ? 0 : 1;
                long diff = b - a - borrow;
                result = diff & MASK;
                carryOut = diff >= 0;
                overflow = (((b ^ a) & (b ^ result)) & 0x8000_0000L) != 0;
                arithmetic = true;
            }
            case 8 -> { // TST
                result = a & b;
                write = false;
                s = true;
            }
            case 9 -> { // TEQ
                result = a ^ b;
                write = false;
                s = true;
            }
            case 10 -> { // CMP
                result = (a - b) & MASK;
                carryOut = a >= b;
                overflow = (((a ^ b) & (a ^ result)) & 0x8000_0000L) != 0;
                write = false;
                s = true;
                arithmetic = true;
            }
            case 11 -> { // CMN
                long sum = a + b;
                result = sum & MASK;
                carryOut = sum > MASK;
                overflow = (((~(a ^ b)) & (a ^ result)) & 0x8000_0000L) != 0;
                write = false;
                s = true;
                arithmetic = true;
            }
            case 12 -> { // ORR
                result = a | b;
            }
            case 13 -> { // MOV
                result = b;
            }
            case 14 -> { // BIC
                result = a & ~b;
            }
            case 15 -> { // MVN
                result = ~b;
            }
            default -> throw new IllegalStateException();
        }
        result &= MASK;
        if (s) {
            if (arithmetic) {
                setNZ(result);
                c = carryOut;
                v = overflow;
            } else {
                setLogicalFlags(result);
            }
        }
        if (write) {
            writeReg(rd, result, at);
        }
        return true;
    }

    /** Saturating, DSP multiply, bit-reversal, extend-and-add and packing instructions. */
    private static boolean isMisc(long insn) {
        long media = insn & 0x0FF0_00F0L;
        return (insn & 0x0FFF_0FF0L) == 0x016F_0F10L                 // CLZ
                || (insn & 0x0F90_00F0L) == 0x0100_0050L             // QADD / QSUB / QDADD / QDSUB
                || (insn & 0x0F90_0090L) == 0x0100_0080L             // SMLAxy / SMULxy / SMLAWy / SMLALxy
                || (insn & 0x0FF0_00F0L) == 0x0040_0090L             // UMAAL
                || (insn & 0x0FBF_0F70L) == 0x06BF_0F30L             // REV / REV16 / RBIT / REVSH
                || media == 0x0680_0070L || media == 0x06C0_0070L    // SXT(A)B16 / UXT(A)B16
                || ((insn & 0x000F_0000L) != 0x000F_0000L
                        && (media == 0x06A0_0070L || media == 0x06B0_0070L
                        || media == 0x06E0_0070L || media == 0x06F0_0070L)) // SXTAB/H, UXTAB/H
                || (insn & 0x0FF0_0030L) == 0x0680_0010L             // PKHBT / PKHTB
                || (insn & 0x0FA0_0030L) == 0x06A0_0010L             // SSAT / USAT
                || (insn & 0x0FF0_00D0L) == 0x0750_0010L             // SMMUL / SMMLA
                || (insn & 0x0FF0_00D0L) == 0x0750_00D0L;            // SMMLS
    }

    private static long saturate(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long halfword(long value, boolean top) {
        return (short) (top ? value >>> 16 : value);
    }

    private void execMisc(long insn, long at) {
        int hi = (int) ((insn >>> 16) & 0xF);
        int mid = (int) ((insn >>> 12) & 0xF);
        int third = (int) ((insn >>> 8) & 0xF);
        long m = readReg((int) (insn & 0xF), at);
        if ((insn & 0x0FFF_0FF0L) == 0x016F_0F10L) { // CLZ
            writeReg(mid, Integer.numberOfLeadingZeros((int) m), at);
        } else if ((insn & 0x0F90_00F0L) == 0x0100_0050L) { // QADD / QSUB / QDADD / QDSUB
            long n2 = sx(readReg(hi, at), 32);
            if ((insn & 0x0040_0000L) != 0) {
                n2 = saturate(2 * n2, Integer.MIN_VALUE, Integer.MAX_VALUE);
            }
            long sum = sx(m, 32) + ((insn & 0x0020_0000L) != 0 ? -n2 : n2);
            writeReg(mid, saturate(sum, Integer.MIN_VALUE, Integer.MAX_VALUE), at);
        } else if ((insn & 0x0F90_0090L) == 0x0100_0080L) { // halfword multiplies
            boolean x = (insn & 0x20) != 0;
            long s = halfword(readReg(third, at), (insn & 0x40) != 0);
            switch ((int) ((insn >>> 21) & 3)) {
                case 0 -> writeReg(hi, halfword(m, x) * s + readReg(mid, at), at); // SMLAxy
                case 1 -> { // SMLAWy / SMULWy
                    long product = (sx(m, 32) * s) >> 16;
                    writeReg(hi, x ? product : product + readReg(mid, at), at);
                }
                case 2 -> { // SMLALxy
                    long sum = ((readReg(hi, at) << 32) | readReg(mid, at)) + halfword(m, x) * s;
                    writeReg(mid, sum, at);
                    writeReg(hi, sum >>> 32, at);
                }
                default -> writeReg(hi, halfword(m, x) * s, at); // SMULxy
            }
        } else if ((insn & 0x0FF0_00F0L) == 0x0040_0090L) { // UMAAL
            long sum = m * readReg(third, at) + readReg(hi, at) + readReg(mid, at);
            writeReg(mid, sum, at);
            writeReg(hi, sum >>> 32, at);
        } else if ((insn & 0x0FBF_0F70L) == 0x06BF_0F30L) {
            int value = (int) m;
            boolean high = (insn & 0x0040_0000L) != 0;
            boolean half = (insn & 0x80) != 0;
            int swapped = Integer.reverseBytes(value);
            writeReg(mid, high ? (half ? Short.reverseBytes((short) value) : Integer.reverse(value))
                    : (half ? Integer.rotateLeft(swapped, 16) : swapped), at);
        } else if ((insn & 0x0F80_00F0L) == 0x0680_0070L) { // SXTAB / SXTAH / UXTAB / UXTAH
            long value = rotateRight(m, (int) ((insn >>> 10) & 3) * 8);
            if ((insn & 0x0020_0000L) == 0) { // the two-halfword forms
                boolean unsigned = (insn & 0x0040_0000L) != 0;
                long low = unsigned ? value & 0xFF : sx(value, 8);
                long high = unsigned ? (value >>> 16) & 0xFF : sx(value >>> 16, 8);
                long n2 = hi == PC ? 0 : readReg(hi, at);
                writeReg(mid, ((n2 + low) & 0xFFFF) | ((((n2 >>> 16) + high) & 0xFFFF) << 16), at);
                return;
            }
            int bits = (insn & 0x0010_0000L) != 0 ? 16 : 8;
            value = (insn & 0x0040_0000L) != 0 ? value & mask(bits) : sx(value, bits);
            writeReg(mid, readReg(hi, at) + value, at);
        } else if ((insn & 0x0FF0_0030L) == 0x0680_0010L) { // PKHBT / PKHTB
            long shifted = operand2(insn & ~0x10L, at, false);
            long n2 = readReg(hi, at);
            writeReg(mid, (insn & 0x40) != 0 ? (n2 & 0xFFFF_0000L) | (shifted & 0xFFFF)
                    : (shifted & 0xFFFF_0000L) | (n2 & 0xFFFF), at);
        } else if ((insn & 0x0FA0_0030L) == 0x06A0_0010L) { // SSAT / USAT
            long shifted = sx(operand2(insn & ~0x10L, at, false), 32);
            int bits = (int) ((insn >>> 16) & 0x1F);
            writeReg(mid, (insn & 0x0040_0000L) != 0 ? saturate(shifted, 0, mask(bits))
                    : saturate(shifted, -(1L << bits), mask(bits)), at);
        } else { // SMMUL / SMMLA / SMMLS
            long product = sx(m, 32) * sx(readReg(third, at), 32);
            long accumulator = mid == 15 ? 0 : readReg(mid, at) << 32;
            long sum = (insn & 0x40) != 0 ? accumulator - product : accumulator + product;
            if ((insn & 0x20) != 0) { // the R forms round
                sum += 0x8000_0000L;
            }
            writeReg(hi, sum >>> 32, at);
        }
    }

    private boolean execMultiply(long insn, long at) {
        long divideKey = insn & 0x0FF0_F0F0L;
        if (divideKey == 0x0730_F010L || divideKey == 0x0710_F010L) { // UDIV / SDIV
            int rd = (int) ((insn >>> 16) & 0xF);
            int rn = (int) (insn & 0xF);
            int rm = (int) ((insn >>> 8) & 0xF);
            int dividend = (int) readReg(rn, at);
            int divisor = (int) readReg(rm, at);
            int result;
            if (divideKey == 0x0730_F010L) {
                result = divisor == 0 ? 0 : Integer.divideUnsigned(dividend, divisor);
            } else {
                result = divisor == 0 ? 0 : dividend / divisor;
            }
            writeReg(rd, result, at);
            return true;
        }
        if ((insn & 0x0FF0_00F0L) == 0x0060_0090L) { // MLS
            int rd = (int) ((insn >>> 16) & 0xF);
            int ra = (int) ((insn >>> 12) & 0xF);
            int rs = (int) ((insn >>> 8) & 0xF);
            int rn = (int) (insn & 0xF);
            long result = (readReg(ra, at) - readReg(rn, at) * readReg(rs, at)) & MASK;
            writeReg(rd, result, at);
            return true;
        }
        if ((insn & 0x0FC0_00F0L) == 0x0000_0090L) { // MUL / MLA
            boolean accumulate = ((insn >>> 21) & 1) != 0;
            boolean s = ((insn >>> 20) & 1) != 0;
            int rd = (int) ((insn >>> 16) & 0xF);
            int rn = (int) ((insn >>> 12) & 0xF);
            int rs = (int) ((insn >>> 8) & 0xF);
            int rm = (int) (insn & 0xF);
            long result = (readReg(rm, at) * readReg(rs, at)) & MASK;
            if (accumulate) {
                result = (result + readReg(rn, at)) & MASK;
            }
            if (s) {
                setNZ(result);
            }
            writeReg(rd, result, at);
            return true;
        }
        if ((insn & 0x0F80_00F0L) == 0x0080_0090L) { // UMULL/UMLAL/SMULL/SMLAL
            boolean signed = ((insn >>> 22) & 1) != 0;
            boolean accumulate = ((insn >>> 21) & 1) != 0;
            boolean s = ((insn >>> 20) & 1) != 0;
            int rdHi = (int) ((insn >>> 16) & 0xF);
            int rdLo = (int) ((insn >>> 12) & 0xF);
            int rs = (int) ((insn >>> 8) & 0xF);
            int rm = (int) (insn & 0xF);
            long a = readReg(rm, at);
            long b = readReg(rs, at);
            long product;
            if (signed) {
                product = sx(a, 32) * sx(b, 32);
            } else {
                product = (a & MASK) * (b & MASK);
            }
            if (accumulate) {
                long acc = (readReg(rdHi, at) << 32) | readReg(rdLo, at);
                product += acc;
            }
            if (s) {
                n = product < 0;
                z = product == 0;
            }
            writeReg(rdLo, product, at);
            writeReg(rdHi, product >>> 32, at);
            return true;
        }
        return false;
    }

    private boolean execMoveWide(long insn, long at) {
        long code = insn & 0x0FF0_0000L;
        if (code == 0x0300_0000L || code == 0x0340_0000L) { // MOVW / MOVT
            int rd = (int) ((insn >>> 12) & 0xF);
            long imm16 = ((((insn >>> 16) & 0xFL) << 12) | (insn & 0xFFFL)) & 0xFFFFL;
            if (code == 0x0300_0000L) {
                writeReg(rd, imm16, at);
            } else {
                writeReg(rd, (readReg(rd, at) & 0xFFFFL) | (imm16 << 16), at);
            }
            return true;
        }
        return false;
    }

    private boolean execLoadStore(long insn, long at) {
        if ((insn & 0x0C00_0000L) != 0x0400_0000L) {
            return false;
        }
        boolean registerOffset = ((insn >>> 25) & 1) != 0;
        boolean pre = ((insn >>> 24) & 1) != 0;
        boolean up = ((insn >>> 23) & 1) != 0;
        boolean byteAccess = ((insn >>> 22) & 1) != 0;
        boolean writeback = ((insn >>> 21) & 1) != 0;
        boolean load = ((insn >>> 20) & 1) != 0;
        int rn = (int) ((insn >>> 16) & 0xF);
        int rd = (int) ((insn >>> 12) & 0xF);
        long offset;
        if (!registerOffset) {
            offset = insn & 0xFFFL;
        } else {
            if ((insn & 0x10) != 0) {
                throw new CpuException("unsupported ARM instruction 0x" + Long.toHexString(insn)
                        + " at 0x" + Long.toHexString(at));
            }
            offset = operand2(insn, at, false);
        }
        if (!up) {
            offset = (-offset) & MASK;
        }
        long base = readReg(rn, at);
        long address;
        if (pre) {
            address = (base + offset) & MASK;
        } else {
            address = base;
        }
        long loaded = 0;
        if (load) {
            loaded = byteAccess ? memory.read8(address) : memory.read32(address);
        } else {
            long value = readReg(rd, at);
            if (byteAccess) {
                memory.write8(address, (int) value);
            } else {
                memory.write32(address, value);
            }
        }
        if (writeback || !pre) {
            if (rn != PC) {
                writeReg(rn, (base + offset) & MASK, at);
            }
        }
        if (load) {
            writeReg(rd, loaded, at);
        }
        return true;
    }

    private boolean execLoadStoreHalf(long insn, long at) {
        if ((insn & 0x0E00_0090L) != 0x0000_0090L) {
            return false;
        }
        int s = (int) ((insn >>> 6) & 1);
        int h = (int) ((insn >>> 5) & 1);
        if (s == 0 && h == 0) {
            return false; // SWP / LDRD / STRD / multiply
        }
        boolean pre = ((insn >>> 24) & 1) != 0;
        boolean up = ((insn >>> 23) & 1) != 0;
        boolean immediate = ((insn >>> 22) & 1) != 0;
        boolean writeback = ((insn >>> 21) & 1) != 0;
        boolean load = ((insn >>> 20) & 1) != 0;
        int rn = (int) ((insn >>> 16) & 0xF);
        int rd = (int) ((insn >>> 12) & 0xF);
        long offset;
        if (immediate) {
            offset = ((insn >>> 4) & 0xF0L) | (insn & 0xFL);
        } else {
            offset = readReg((int) (insn & 0xF), at);
        }
        if (!up) {
            offset = (-offset) & MASK;
        }
        long base = readReg(rn, at);
        long address = pre ? (base + offset) & MASK : base;
        if (s == 1 && !load) {
            // LDRD (H=0) / STRD (H=1): bit 20 is inverted for these.
            if (h == 0) {
                long lo = memory.read32(address);
                long hi = memory.read32((address + 4) & MASK);
                if (writeback || !pre) {
                    if (rn != PC) {
                        writeReg(rn, (base + offset) & MASK, at);
                    }
                }
                writeReg(rd, lo, at);
                writeReg(rd + 1, hi, at);
            } else {
                memory.write32(address, readReg(rd, at));
                memory.write32((address + 4) & MASK, readReg(rd + 1, at));
                if (writeback || !pre) {
                    if (rn != PC) {
                        writeReg(rn, (base + offset) & MASK, at);
                    }
                }
            }
            return true;
        }
        if (load) {
            long value;
            if (h == 1) {
                value = memory.read16(address);
                if (s == 1) {
                    value = sx(value, 16) & MASK;
                }
            } else {
                value = memory.read8(address);
                value = sx(value, 8) & MASK;
            }
            if (writeback || !pre) {
                if (rn != PC) {
                    writeReg(rn, (base + offset) & MASK, at);
                }
            }
            writeReg(rd, value, at);
        } else {
            if (h == 0) {
                throw new CpuException("halfword store requires H=1");
            }
            memory.write16(address, (int) readReg(rd, at));
            if (writeback || !pre) {
                if (rn != PC) {
                    writeReg(rn, (base + offset) & MASK, at);
                }
            }
        }
        return true;
    }

    @ExplodeLoop
    private boolean execBlockTransfer(long insn, long at) {
        if ((insn & 0x0E00_0000L) != 0x0800_0000L) {
            return false;
        }
        if (((insn >>> 22) & 1) != 0) {
            throw new CpuException("ARM user-mode LDM/STM (S=1) is not supported");
        }
        boolean pre = ((insn >>> 24) & 1) != 0;
        boolean up = ((insn >>> 23) & 1) != 0;
        boolean writeback = ((insn >>> 21) & 1) != 0;
        boolean load = ((insn >>> 20) & 1) != 0;
        int rn = (int) ((insn >>> 16) & 0xF);
        int list = (int) (insn & 0xFFFFL);
        int count = Integer.bitCount(list);
        if (count == 0) {
            return true;
        }
        long base = readReg(rn, at);
        long start;
        if (up) {
            start = pre ? (base + 4) & MASK : base;
        } else {
            start = pre ? (base - 4L * count) & MASK : (base - 4L * count + 4) & MASK;
        }
        long address = start;
        for (int reg = 0; reg < 16; reg++) {
            if ((list & (1 << reg)) == 0) {
                continue;
            }
            if (load) {
                long value = memory.read32(address);
                writeReg(reg, value, at);
            } else {
                memory.write32(address, readReg(reg, at));
            }
            address = (address + 4) & MASK;
        }
        if (writeback) {
            long newBase = up ? (base + 4L * count) & MASK : (base - 4L * count) & MASK;
            if (rn != PC) {
                writeReg(rn, newBase, at);
            }
        }
        return true;
    }

    private boolean execExtend(long insn, long at) {
        long key = insn & 0x0FFF_00F0L;
        int kind;
        if (key == 0x06AF_0070L) kind = 0; // SXTB
        else if (key == 0x06EF_0070L) kind = 1; // UXTB
        else if (key == 0x06BF_0070L) kind = 2; // SXTH
        else if (key == 0x06FF_0070L) kind = 3; // UXTH
        else return false;
        int rd = (int) ((insn >>> 12) & 0xF);
        int rm = (int) (insn & 0xF);
        int rot = (int) ((insn >>> 10) & 3);
        long value = rotateRight(readReg(rm, at), rot * 8);
        long result = switch (kind) {
            case 0 -> sx(value, 8) & MASK;
            case 1 -> value & 0xFFL;
            case 2 -> sx(value, 16) & MASK;
            default -> value & 0xFFFFL;
        };
        writeReg(rd, result, at);
        return true;
    }

    private boolean execBitField(long insn, long at) {
        long key = insn & 0x0FE0_0000L;
        if (key != 0x07A0_0000L && key != 0x07C0_0000L && key != 0x07E0_0000L) {
            return false;
        }
        int op = (int) ((insn >>> 21) & 0xF);
        if (op != 13 && op != 14 && op != 15) {
            return false;
        }
        long fixed = (insn >>> 4) & 7;
        if (op == 14 ? fixed != 1 : fixed != 5) {
            return false;
        }
        int rd = (int) ((insn >>> 12) & 0xF);
        int rn = (int) (insn & 0xF);
        int lsb = (int) ((insn >>> 7) & 0x1F);
        int field = (int) ((insn >>> 16) & 0x1F);
        int width = op == 14 ? field - lsb + 1 : field + 1;
        if (width <= 0 || lsb + width > 32) {
            throw new CpuException("invalid ARM bitfield instruction 0x" + Long.toHexString(insn)
                    + " at 0x" + Long.toHexString(at));
        }
        long mask = width == 32 ? MASK : ((1L << width) - 1) << lsb;
        long source = readReg(rn, at);
        long result;
        if (op == 15) { // UBFX
            result = (source >>> lsb) & (mask >>> lsb);
        } else if (op == 13) { // SBFX
            result = sx((source >>> lsb) & (mask >>> lsb), width) & MASK;
        } else if (rn == 15) { // BFC
            result = readReg(rd, at) & ~mask & MASK;
        } else { // BFI
            result = ((readReg(rd, at) & ~mask) | ((source << lsb) & mask)) & MASK;
        }
        writeReg(rd, result, at);
        return true;
    }

    private boolean execSvc(long insn, long at) {
        if ((insn & 0x0F00_0000L) != 0x0F00_0000L) {
            return false;
        }
        if (((insn >>> 24) & 0xF) != 0) {
            // SVC is encoded with cond=14 and bits 27..24 = 1111.
            if (((insn >>> 24) & 0xF) != 0xF) {
                return false;
            }
        }
        long number = readReg(7, at);
        long result = syscalls.dispatch(Arch.ARM32, number,
                readReg(0, at), readReg(1, at), readReg(2, at),
                readReg(3, at), readReg(4, at), readReg(5, at));
        r[0] = result & MASK;
        return true;
    }
}
