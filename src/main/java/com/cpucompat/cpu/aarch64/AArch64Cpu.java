/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.aarch64;

import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuState;
import com.cpucompat.cpu.InstructionCache;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import com.oracle.truffle.api.nodes.ExplodeLoop;

/**
 * A64 interpreter. It covers the commonly generated integer instruction
 * families: add/subtract, logical, move wide, bitfield, branches, conditional
 * select, multiply/divide and integer loads/stores. Floating point, SIMD,
 * atomics, exception return and system registers are not implemented.
 */
public final class AArch64Cpu extends AbstractCpu {
    /** Guest registers. Regions share the array and work on a copy of the other fields. */
    private static final class State extends CpuState {
        final long[] x;
        long sp;
        boolean flagN;
        boolean flagZ;
        boolean flagC;
        boolean flagV;

        State(long[] x) {
            this.x = x;
        }

        void copyFrom(State other) {
            pc = other.pc;
            sp = other.sp;
            flagN = other.flagN;
            flagZ = other.flagZ;
            flagC = other.flagC;
            flagV = other.flagV;
        }
    }

    private final State state = new State(new long[31]);
    private final InstructionCache insnCache = new InstructionCache();
    private static final int KIND_CACHE_SIZE = 16384;
    private static final int K_SLOW = 0;
    private static final int K_ADR = 1;
    private static final int K_ADDSUB_IMM = 2;
    private static final int K_LOGICAL_IMM = 3;
    private static final int K_MOVEWIDE = 4;
    private static final int K_BITFIELD = 5;
    private static final int K_EXTR = 6;
    private static final int K_LOGICAL_REG = 7;
    private static final int K_ADDSUB_REG = 8;
    private static final int K_CSEL = 9;
    private static final int K_DP2 = 10;
    private static final int K_DP3 = 11;
    private static final int K_PAIR = 12;
    private static final int K_LOADSTORE_IMM = 13;
    private static final int K_LOADSTORE_UNSCALED = 14;
    private static final int K_LOAD_LITERAL = 15;
    private static final int K_B = 16;
    private static final int K_BCOND = 17;
    private static final int K_CBZ = 18;
    private static final int K_TBZ = 19;
    private static final int K_BR = 20;
    private static final int K_BLR = 21;
    private static final int K_RET = 22;
    private static final int K_SVC = 23;
    private static final int K_NOP = 24;
    private static final int K_ADC = 25;
    private static final int K_CCMP = 26;
    private static final int K_DP1 = 27;
    private final long[] kindPc = new long[KIND_CACHE_SIZE];
    private final long[] kindVersion = new long[KIND_CACHE_SIZE];
    private final int[] kindWord = new int[KIND_CACHE_SIZE];
    private final byte[] kindCode = new byte[KIND_CACHE_SIZE];
    private final long[] vlo = new long[32];
    private final long[] vhi = new long[32];

    public AArch64Cpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.AARCH64;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(state.x, 0);
        java.util.Arrays.fill(vlo, 0);
        java.util.Arrays.fill(vhi, 0);
        java.util.Arrays.fill(kindPc, Long.MIN_VALUE);
        state.pc = entry;
        state.sp = stackPointer;
        state.flagN = state.flagZ = state.flagC = state.flagV = false;
    }

    @Override
    public long register(int index) {
        return index == 31 ? state.sp : state.x[index];
    }

    private static long widthMask(boolean sf) {
        return sf ? -1L : 0xFFFF_FFFFL;
    }

    private long readX(State st, int reg, boolean sf) {
        if (reg == 31) {
            return 0;
        }
        return sf ? st.x[reg] : st.x[reg] & 0xFFFF_FFFFL;
    }

    private void writeX(State st, int reg, long value, boolean sf) {
        if (reg != 31) {
            st.x[reg] = sf ? value : value & 0xFFFF_FFFFL;
        }
    }

    private long readSp(State st, int reg, boolean sf) {
        return reg == 31 ? (sf ? st.sp : st.sp & 0xFFFF_FFFFL) : readX(st, reg, sf);
    }

    private void writeSp(State st, int reg, long value, boolean sf) {
        if (reg == 31) {
            st.sp = sf ? value : value & 0xFFFF_FFFFL;
        } else {
            writeX(st, reg, value, sf);
        }
    }

    private void setAddFlags(State st, long a, long b, long result, boolean subtract, boolean sf) {
        int bits = sf ? 64 : 32;
        long sign = 1L << (bits - 1);
        long mask = widthMask(sf);
        a &= mask;
        b &= mask;
        result &= mask;
        st.flagN = (result & sign) != 0;
        st.flagZ = result == 0;
        if (subtract) {
            st.flagC = bits == 64 ? Long.compareUnsigned(a, b) >= 0 : a >= b;
            st.flagV = (((a ^ b) & (a ^ result)) & sign) != 0;
        } else {
            st.flagC = bits == 64 ? Long.compareUnsigned(result, a) < 0 : (a + b) > mask;
            st.flagV = ((~(a ^ b) & (a ^ result)) & sign) != 0;
        }
    }

    private void setLogicalFlags(State st, long result, boolean sf) {
        long sign = 1L << (sf ? 63 : 31);
        result &= widthMask(sf);
        st.flagN = (result & sign) != 0;
        st.flagZ = result == 0;
        st.flagC = false;
        st.flagV = false;
    }

    private boolean conditionHolds(State st, int cond) {
        boolean result = switch (cond >> 1) {
            case 0 -> st.flagZ;                       // EQ / NE
            case 1 -> st.flagC;                       // CS / CC
            case 2 -> st.flagN;                       // MI / PL
            case 3 -> st.flagV;                       // VS / VC
            case 4 -> st.flagC && !st.flagZ;             // HI / LS
            case 5 -> st.flagN == st.flagV;              // GE / LT
            case 6 -> !st.flagZ && st.flagN == st.flagV;    // GT / LE
            default -> true;                       // AL / NV
        };
        if (cond == 15) {
            return true; // NV behaves like AL in ConditionHolds
        }
        return (cond & 1) != 0 ? !result : result;
    }

    private static long shiftValue(long value, int type, int amount, boolean sf) {
        if (!sf) {
            int v = (int) value;
            int sh = amount & 31;
            int r = switch (type) {
                case 0 -> v << sh;
                case 1 -> v >>> sh;
                case 2 -> v >> sh;
                case 3 -> Integer.rotateRight(v, sh);
                default -> throw new IllegalArgumentException("shift type");
            };
            return r & 0xFFFF_FFFFL;
        }
        int sh = amount & 63;
        return switch (type) {
            case 0 -> value << sh;
            case 1 -> value >>> sh;
            case 2 -> value >> sh;
            case 3 -> Long.rotateRight(value, sh);
            default -> throw new IllegalArgumentException("shift type");
        };
    }

    private static long rotateRight(long value, int amount, int width) {
        if (width == 64) {
            return Long.rotateRight(value, amount & 63);
        }
        long mask = (1L << width) - 1;
        long v = value & mask;
        int a = amount & (width - 1);
        if (a == 0) {
            return v;
        }
        return ((v >>> a) | (v << (width - a))) & mask;
    }

    /**
     * Implements the AArch64 DecodeBitMasks function. Returns {wmask, tmask}
     * or null for an invalid encoding.
     */
    @ExplodeLoop
    private static long[] decodeBitMasks(int bigN, int imms, int immr, boolean immediate, boolean sf) {
        int highest = (bigN << 6) | ((~imms) & 0x3F);
        if (highest == 0) {
            return null;
        }
        int len = 31 - Integer.numberOfLeadingZeros(highest);
        if (len < 1 || len > 6 || (!sf && len > 5)) {
            return null;
        }
        int esize = 1 << len;
        int levels = esize - 1;
        int s = imms & levels;
        int r = immr & levels;
        if (immediate && s == levels) {
            return null;
        }
        int diff = (s - r) & levels;
        long welem = s + 1 >= 64 ? -1L : (1L << (s + 1)) - 1;
        long telem = diff + 1 >= 64 ? -1L : (1L << (diff + 1)) - 1;
        long w = rotateRight(welem, r, esize);
        for (int i = esize; i < 64; i <<= 1) {
            w |= w << i;
        }
        long t = telem;
        for (int i = esize; i < 64; i <<= 1) {
            t |= t << i;
        }
        long mask = widthMask(sf);
        return new long[]{w & mask, t & mask};
    }

    private static int classify(long insn) {
        if ((insn & 0x1F00_0000L) == 0x1000_0000L) {
            return K_ADR;
        }
        if ((insn & 0x1F80_0000L) == 0x1100_0000L) {
            return K_ADDSUB_IMM;
        }
        if ((insn & 0x1F80_0000L) == 0x1200_0000L) {
            return K_LOGICAL_IMM;
        }
        if ((insn & 0x1F80_0000L) == 0x1280_0000L) {
            return K_MOVEWIDE;
        }
        if ((insn & 0x1F80_0000L) == 0x1300_0000L) {
            return K_BITFIELD;
        }
        if ((insn & 0x7F80_0000L) == 0x1380_0000L) {
            return K_EXTR;
        }
        if ((insn & 0x1F00_0000L) == 0x0A00_0000L) {
            return K_LOGICAL_REG;
        }
        if ((insn & 0x1F00_0000L) == 0x0B00_0000L) {
            return K_ADDSUB_REG;
        }
        if ((insn & 0x1FE0_0000L) == 0x1A80_0000L) {
            return K_CSEL;
        }
        if ((insn & 0x1FE0_FC00L) == 0x1A00_0000L) {
            return K_ADC;
        }
        if ((insn & 0x3FE0_0410L) == 0x3A40_0000L) {
            return K_CCMP;
        }
        if ((insn & 0x7FFF_0000L) == 0x5AC0_0000L) {
            return K_DP1;
        }
        if ((insn & 0x7FE0_0000L) == 0x1AC0_0000L) {
            return K_DP2;
        }
        if ((insn & 0x7F00_0000L) == 0x1B00_0000L) {
            return K_DP3;
        }
        if (((insn & 0x3C00_0000L) == 0x2800_0000L) || ((insn & 0x3C00_0000L) == 0x2C00_0000L)) {
            return K_PAIR;
        }
        if ((insn & 0x3F00_0000L) == 0x3900_0000L) {
            return K_LOADSTORE_IMM;
        }
        if ((insn & 0x3F00_0000L) == 0x3800_0000L) {
            return K_LOADSTORE_UNSCALED;
        }
        if ((insn & 0x3F00_0000L) == 0x1800_0000L) {
            return K_LOAD_LITERAL;
        }
        if ((insn & 0x7C00_0000L) == 0x1400_0000L) {
            return K_B;
        }
        if ((insn & 0xFF00_0010L) == 0x5400_0000L) {
            return K_BCOND;
        }
        if ((insn & 0x7E00_0000L) == 0x3400_0000L) {
            return K_CBZ;
        }
        if ((insn & 0x7E00_0000L) == 0x3600_0000L) {
            return K_TBZ;
        }
        if ((insn & 0xFFFF_FC1FL) == 0xD61F_0000L) {
            return K_BR;
        }
        if ((insn & 0xFFFF_FC1FL) == 0xD63F_0000L) {
            return K_BLR;
        }
        if ((insn & 0xFFFF_FC1FL) == 0xD65F_0000L) {
            return K_RET;
        }
        if ((insn & 0xFFE0_001FL) == 0xD400_0001L) {
            return K_SVC;
        }
        // Hints (NOP, YIELD, BTI, PAC*SP) and barriers have no effect on a single thread.
        if ((insn & 0xFFFF_F01FL) == 0xD503_201FL || (insn & 0xFFFF_F01FL) == 0xD503_301FL) {
            return K_NOP;
        }
        return K_SLOW;
    }

    @Override
    public void step() {
        long at = state.pc;
        long version = memory.codeVersion(at);
        long insn;
        int kind;
        if (version >= 0) {
            int slot = (int) (at >>> 2) & (KIND_CACHE_SIZE - 1);
            if (kindPc[slot] == at && kindVersion[slot] == version) {
                insn = kindWord[slot] & 0xFFFF_FFFFL;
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
        execute(state, kind, at, insn);
    }

    @Override
    public boolean supportsRegions() {
        return true;
    }

    @Override
    public RegionInstruction decodeForRegion(long at) {
        long insn = memory.read32(at);
        int traits;
        switch (classify(insn)) {
            case K_B, K_BCOND, K_CBZ, K_TBZ, K_BR, K_BLR, K_RET -> traits = RegionInstruction.BRANCH;
            case K_PAIR -> traits = (insn & 0x0040_0000L) == 0 ? RegionInstruction.STORE : 0;
            case K_LOADSTORE_IMM, K_LOADSTORE_UNSCALED -> // vector forms encode stores differently
                    traits = (insn & 0x00C0_0000L) == 0 || (insn & 0x0400_0000L) != 0
                            ? RegionInstruction.STORE : 0;
            case K_SVC, K_SLOW -> {
                return null;
            }
            default -> traits = 0;
        }
        return new RegionInstruction.Word(at, at + 4, traits, insn);
    }

    @Override
    public CpuState enterRegion() {
        State copy = new State(state.x);
        copy.copyFrom(state);
        return copy;
    }

    @Override
    public void leaveRegion(CpuState copy) {
        state.copyFrom((State) copy);
    }

    @Override
    public long pc() {
        return state.pc;
    }

    @Override
    public void executeInRegion(CpuState st, RegionInstruction instruction) {
        long insn = ((RegionInstruction.Word) instruction).word;
        execute((State) st, classify(insn), instruction.address, insn);
    }

    private void execute(State st, int kind, long at, long insn) {
        long next = at + 4;
        boolean sf = (insn & 0x8000_0000L) != 0;
        int rd = (int) (insn & 31);
        int rn = (int) ((insn >>> 5) & 31);
        int rm = (int) ((insn >>> 16) & 31);
        if (kind == K_SLOW) {
            throw unsupported(insn, at);
        }
        executeKind(st, kind, at, insn, next, sf, rd, rn, rm);
    }

    private void executeKind(State st, int kind, long at, long insn, long next, boolean sf, int rd, int rn, int rm) {
        switch (kind) {
            case K_ADR -> {
            long immlo = (insn >>> 29) & 3;
            long immhi = (insn >>> 5) & 0x7FFFF;
            long imm = sx((immhi << 2) | immlo, 21);
            if ((insn & 0x8000_0000L) != 0) { // ADRP
                writeX(st, rd, (at & ~0xFFFL) + (imm << 12), true);
            } else { // ADR
                writeX(st, rd, at + imm, true);
            }
            st.pc = next;
            return;
            }
            case K_ADDSUB_IMM -> {
            boolean subtract = (insn & 0x4000_0000L) != 0;
            boolean setFlags = (insn & 0x2000_0000L) != 0;
            boolean sh = (insn & 0x0040_0000L) != 0;
            long imm = (insn >>> 10) & 0xFFF;
            if (sh) {
                imm <<= 12;
            }
            long mask = widthMask(sf);
            long a = readSp(st, rn, sf) & mask;
            long b = imm & mask;
            long result = (subtract ? a - b : a + b) & mask;
            if (setFlags) {
                setAddFlags(st, a, b, result, subtract, sf);
                writeX(st, rd, result, sf); // Rd = 31 is XZR
            } else {
                writeSp(st, rd, result, sf);
            }
            st.pc = next;
            return;
            }
            case K_LOGICAL_IMM -> {
            int opc = (int) ((insn >>> 29) & 3);
            int bigN = (int) ((insn >>> 22) & 1);
            int immr = (int) ((insn >>> 16) & 0x3F);
            int imms = (int) ((insn >>> 10) & 0x3F);
            if (!sf && bigN != 0) {
                throw illegal(insn, at);
            }
            long[] masks = decodeBitMasks(bigN, imms, immr, true, sf);
            if (masks == null) {
                throw illegal(insn, at);
            }
            long imm = masks[0];
            long a = readX(st, rn, sf);
            long result = switch (opc) {
                case 0 -> a & imm;
                case 1 -> a | imm;
                case 2 -> a ^ imm;
                case 3 -> a & imm;
                default -> throw new IllegalStateException();
            } & widthMask(sf);
            if (opc == 3) {
                setLogicalFlags(st, result, sf);
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_MOVEWIDE -> {
            int opc = (int) ((insn >>> 29) & 3);
            int hw = (int) ((insn >>> 21) & 3);
            long imm16 = (insn >>> 5) & 0xFFFF;
            if (opc == 1 || (!sf && hw >= 2)) {
                throw illegal(insn, at);
            }
            int shift = hw * 16;
            long mask = widthMask(sf);
            long value = switch (opc) {
                case 0 -> ~(imm16 << shift);                 // MOVN
                case 2 -> imm16 << shift;                    // MOVZ
                case 3 -> (readX(st, rd, sf) & ~(0xFFFFL << shift)) | (imm16 << shift); // MOVK
                default -> 0;
            } & mask;
            writeX(st, rd, value, sf);
            st.pc = next;
            return;
            }
            case K_BITFIELD -> {
            int opc = (int) ((insn >>> 29) & 3);
            int bigN = (int) ((insn >>> 22) & 1);
            int immr = (int) ((insn >>> 16) & 0x3F);
            int imms = (int) ((insn >>> 10) & 0x3F);
            if (opc == 3 || bigN != (sf ? 1 : 0)
                    || (!sf && ((immr & 0x20) != 0 || (imms & 0x20) != 0))) {
                throw illegal(insn, at);
            }
            long[] masks = decodeBitMasks(bigN, imms, immr, false, sf);
            if (masks == null) {
                throw illegal(insn, at);
            }
            long wmask = masks[0];
            long tmask = masks[1];
            long mask = widthMask(sf);
            long src = readX(st, rn, sf);
            long ror = rotateRight(src, immr, sf ? 64 : 32) & mask;
            long result;
            if (opc == 0) { // SBFM
                long bot = ror & wmask;
                long top = ((src >>> imms) & 1) != 0 ? mask : 0;
                result = (top & ~tmask) | (bot & tmask);
            } else if (opc == 1) { // BFM
                long dst = readX(st, rd, sf);
                long bot = (dst & ~wmask) | (ror & wmask);
                result = (dst & ~tmask) | (bot & tmask);
            } else { // UBFM
                result = ror & wmask & tmask;
            }
            writeX(st, rd, result & mask, sf);
            st.pc = next;
            return;
            }
            case K_EXTR -> {
            int imms = (int) ((insn >>> 10) & 0x3F);
            long a = readX(st, rn, sf);
            long b = readX(st, rm, sf);
            long result;
            if (sf) {
                result = imms == 0 ? b : (b >>> imms) | (a << (64 - imms));
            } else {
                int m = imms & 31;
                long a32 = a & 0xFFFF_FFFFL;
                long b32 = b & 0xFFFF_FFFFL;
                result = m == 0 ? b32 : (b32 >>> m) | (a32 << (32 - m));
                result &= 0xFFFF_FFFFL;
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_LOGICAL_REG -> {
            int opc = (int) ((insn >>> 29) & 3);
            int shiftType = (int) ((insn >>> 22) & 3);
            int invert = (int) ((insn >>> 21) & 1);
            int shift = (int) ((insn >>> 10) & 0x3F);
            if (!sf && shift >= 32) {
                throw illegal(insn, at);
            }
            long mask = widthMask(sf);
            long a = readX(st, rn, sf);
            long b = shiftValue(readX(st, rm, sf), shiftType, shift, sf);
            if (invert != 0) {
                b = ~b & mask;
            }
            long result = switch (opc) {
                case 0 -> a & b;
                case 1 -> a | b;
                case 2 -> a ^ b;
                case 3 -> a & b;
                default -> throw new IllegalStateException();
            } & mask;
            if (opc == 3) {
                setLogicalFlags(st, result, sf);
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_ADDSUB_REG -> {
            boolean subtract = (insn & 0x4000_0000L) != 0;
            boolean setFlags = (insn & 0x2000_0000L) != 0;
            boolean extended = (insn & 0x0020_0000L) != 0;
            int bits23_22 = (int) ((insn >>> 22) & 3);
            long mask = widthMask(sf);
            long a;
            long b;
            if (!extended) {
                if (bits23_22 == 3) {
                    throw illegal(insn, at);
                }
                int shift = (int) ((insn >>> 10) & 0x3F);
                if (!sf && shift >= 32) {
                    throw illegal(insn, at);
                }
                a = readX(st, rn, sf);
                b = shiftValue(readX(st, rm, sf), bits23_22, shift, sf);
            } else {
                if (bits23_22 != 0) {
                    throw illegal(insn, at);
                }
                int option = (int) ((insn >>> 13) & 7);
                int shift = (int) ((insn >>> 10) & 7);
                a = readSp(st, rn, sf);
                b = extendReg(readX(st, rm, sf), option) << shift;
            }
            a &= mask;
            b &= mask;
            long result = (subtract ? a - b : a + b) & mask;
            if (setFlags) {
                setAddFlags(st, a, b, result, subtract, sf);
                writeX(st, rd, result, sf);
            } else if (extended) {
                writeSp(st, rd, result, sf);
            } else {
                writeX(st, rd, result, sf); // Rd = 31 is XZR in the shifted register form
            }
            st.pc = next;
            return;
            }
            case K_ADC -> { // ADC / ADCS / SBC / SBCS
            long a = readX(st, rn, sf);
            long b = readX(st, rm, sf);
            if ((insn & 0x4000_0000L) != 0) {
                b = ~b & widthMask(sf);
            }
            long result = (a + b + (st.flagC ? 1 : 0)) & widthMask(sf);
            if ((insn & 0x2000_0000L) != 0) {
                int shift = sf ? 63 : 31;
                st.flagC = ((((a & b) | ((a | b) & ~result)) >>> shift) & 1) != 0;
                st.flagV = ((((a ^ result) & (b ^ result)) >>> shift) & 1) != 0;
                st.flagN = ((result >>> shift) & 1) != 0;
                st.flagZ = result == 0;
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_CCMP -> { // CCMN / CCMP, register or immediate
            if (conditionHolds(st, (int) ((insn >>> 12) & 0xF))) {
                boolean subtract = (insn & 0x4000_0000L) != 0;
                long a = readX(st, rn, sf);
                long b = (insn & 0x800) != 0 ? rm : readX(st, rm, sf);
                setAddFlags(st, a, b, subtract ? a - b : a + b, subtract, sf);
            } else {
                st.flagN = (insn & 8) != 0;
                st.flagZ = (insn & 4) != 0;
                st.flagC = (insn & 2) != 0;
                st.flagV = (insn & 1) != 0;
            }
            st.pc = next;
            return;
            }
            case K_DP1 -> {
            long value = readX(st, rn, sf);
            int opcode = (int) ((insn >>> 10) & 0x3F);
            long result;
            switch (opcode) {
                case 0 -> result = sf ? Long.reverse(value) : Integer.reverse((int) value); // RBIT
                case 1 -> result = ((value >>> 8) & 0x00FF_00FF_00FF_00FFL)
                        | ((value & 0x00FF_00FF_00FF_00FFL) << 8);                          // REV16
                case 2 -> result = sf ? Long.rotateLeft(Long.reverseBytes(value), 32)
                        : Integer.reverseBytes((int) value);                                // REV32 / REV
                case 3 -> {                                                                 // REV
                    if (!sf) {
                        throw illegal(insn, at);
                    }
                    result = Long.reverseBytes(value);
                }
                case 4 -> result = sf ? Long.numberOfLeadingZeros(value)
                        : Integer.numberOfLeadingZeros((int) value);                        // CLZ
                case 5 -> result = sf ? Long.numberOfLeadingZeros(value ^ (value >> 63)) - 1
                        : Integer.numberOfLeadingZeros((int) value ^ ((int) value >> 31)) - 1; // CLS
                default -> throw unsupported(insn, at);
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_CSEL -> {
            int op = (int) ((insn >>> 30) & 1);
            boolean setFlags = (insn & 0x2000_0000L) != 0;
            int op2 = (int) ((insn >>> 10) & 3);
            int cond = (int) ((insn >>> 12) & 0xF);
            if (setFlags || op2 >= 2) {
                throw unsupported(insn, at);
            }
            long mask = widthMask(sf);
            long result;
            if (conditionHolds(st, cond)) {
                result = readX(st, rn, sf);
            } else {
                long b = readX(st, rm, sf);
                result = switch (op * 2 + op2) {
                    case 0 -> b;               // CSEL
                    case 1 -> b + 1;           // CSINC
                    case 2 -> ~b;              // CSINV
                    case 3 -> -b;              // CSNEG
                    default -> throw new IllegalStateException();
                };
            }
            writeX(st, rd, result & mask, sf);
            st.pc = next;
            return;
            }
            case K_DP2 -> {
            int opcode = (int) ((insn >>> 10) & 0x3F);
            long result;
            if (opcode == 2 || opcode == 3) { // UDIV / SDIV
                if (!sf) {
                    int a = (int) readX(st, rn, false);
                    int b = (int) readX(st, rm, false);
                    result = opcode == 2
                            ? (b == 0 ? 0 : (int) ((a & 0xFFFF_FFFFL) / (b & 0xFFFF_FFFFL)))
                            : (b == 0 ? 0 : (a == Integer.MIN_VALUE && b == -1) ? a : a / b);
                } else {
                    long a = readX(st, rn, true);
                    long b = readX(st, rm, true);
                    result = opcode == 2
                            ? (b == 0 ? 0 : Long.divideUnsigned(a, b))
                            : (b == 0 ? 0 : (a == Long.MIN_VALUE && b == -1) ? a : a / b);
                }
            } else if (opcode >= 8 && opcode <= 11) { // LSLV / LSRV / ASRV / RORV
                long amount = readX(st, rm, sf);
                result = shiftValue(readX(st, rn, sf), opcode - 8, (int) amount, sf);
            } else {
                throw unsupported(insn, at);
            }
            writeX(st, rd, result, sf);
            st.pc = next;
            return;
            }
            case K_DP3 -> {
            int op31 = (int) ((insn >>> 21) & 7);
            int o0 = (int) ((insn >>> 15) & 1);
            int ra = (int) ((insn >>> 10) & 31);
            if (op31 == 0) { // MADD / MSUB
                long mask = widthMask(sf);
                long product = (readX(st, rn, sf) * readX(st, rm, sf)) & mask;
                long addend = readX(st, ra, sf);
                long result = (o0 == 0 ? addend + product : addend - product) & mask;
                writeX(st, rd, result, sf);
            } else if (sf && (op31 == 1 || op31 == 5)) { // SMADDL/SMSUBL, UMADDL/UMSUBL
                long a = readX(st, rn, false);
                long b = readX(st, rm, false);
                long product = op31 == 1 ? (long) (int) a * (long) (int) b : a * b;
                long addend = readX(st, ra, true);
                writeX(st, rd, o0 == 0 ? addend + product : addend - product, true);
            } else if (sf && op31 == 2) { // SMULH
                writeX(st, rd, Math.multiplyHigh(readX(st, rn, true), readX(st, rm, true)), true);
            } else if (sf && op31 == 6) { // UMULH
                writeX(st, rd, mulhu(readX(st, rn, true), readX(st, rm, true)), true);
            } else {
                throw unsupported(insn, at);
            }
            st.pc = next;
            return;
            }
            case K_PAIR -> {
                boolean vectorPair = (insn & 0x3C00_0000L) == 0x2C00_0000L;
            int opc = (int) ((insn >>> 30) & 3);
            int mode = (int) ((insn >>> 23) & 7);
            boolean load = (insn & 0x0040_0000L) != 0;
            int rt2 = (int) ((insn >>> 10) & 31);
            if (mode > 3 || (!vectorPair && (opc == 3 || (opc == 1 && !load)))) { // STGP is not supported
                throw unsupported(insn, at);
            }
            if (vectorPair) {
                if (opc != 2) { // only 128-bit Q pairs are implemented
                    throw unsupported(insn, at);
                }
                long offset = sx((insn >>> 15) & 0x7F, 7) << 4;
                long base = readSp(st, rn, true);
                long address = (mode == 1) ? base : base + offset;
                if (load) {
                    vlo[rd] = memory.read64(address);
                    vhi[rd] = memory.read64(address + 8);
                    vlo[rt2] = memory.read64(address + 16);
                    vhi[rt2] = memory.read64(address + 24);
                } else {
                    memory.write64(address, vlo[rd]);
                    memory.write64(address + 8, vhi[rd]);
                    memory.write64(address + 16, vlo[rt2]);
                    memory.write64(address + 24, vhi[rt2]);
                }
                if (mode == 1 || mode == 3) {
                    writeSp(st, rn, base + offset, true);
                }
                st.pc = next;
                return;
            }
            boolean is64 = opc == 2;
            boolean signedWordPair = opc == 1; // LDPSW
            int scale = is64 ? 3 : 2;
            long offset = sx((insn >>> 15) & 0x7F, 7) << scale;
            long base = readSp(st, rn, true);
            long address = (mode == 1) ? base : base + offset;
            long writeBack = base + offset;
            long first = 0;
            long second = 0;
            if (load) {
                if (is64) {
                    first = memory.read64(address);
                    second = memory.read64(address + 8);
                } else {
                    first = memory.read32(address);
                    second = memory.read32(address + 4);
                }
            } else {
                first = readX(st, rd, is64);
                second = readX(st, rt2, is64);
                if (is64) {
                    memory.write64(address, first);
                    memory.write64(address + 8, second);
                } else {
                    memory.write32(address, first);
                    memory.write32(address + 4, second);
                }
            }
            if (load) {
                if (signedWordPair) {
                    writeX(st, rd, (int) first, true);
                    writeX(st, rt2, (int) second, true);
                } else {
                    writeX(st, rd, first, is64);
                    writeX(st, rt2, second, is64);
                }
            }
            if (mode == 1 || mode == 3) {
                writeSp(st, rn, writeBack, true);
            }
            st.pc = next;
            return;
            }
            case K_LOADSTORE_IMM -> {
            int size = (int) ((insn >>> 30) & 3);
            int opc = (int) ((insn >>> 22) & 3);
            long imm12 = (insn >>> 10) & 0xFFF;
            long address = readSp(st, rn, true) + (imm12 << size);
            loadOrStore(st, insn, at, size, opc, rd, address);
            st.pc = next;
            return;
            }
            case K_LOADSTORE_UNSCALED -> {
            int size = (int) ((insn >>> 30) & 3);
            int opc = (int) ((insn >>> 22) & 3);
            int mode = (int) ((insn >>> 10) & 3);
            long base = readSp(st, rn, true);
            if ((insn & 0x0020_0000L) != 0 && mode == 2) {
                // Register offset: [Xn, Xm, extend {, LSL #size}]
                int indexReg = (int) ((insn >>> 16) & 31);
                int option = (int) ((insn >>> 13) & 7);
                boolean scaled = (insn & 0x0000_1000L) != 0;
                long index = readX(st, indexReg, true);
                if (option == 2) { // UXTW
                    index &= 0xFFFF_FFFFL;
                } else if (option == 6) { // SXTW
                    index = (int) index;
                } else if (option != 3 && option != 7) { // UXTX / SXTX
                    throw unsupported(insn, at);
                }
                if (scaled) {
                    index <<= size;
                }
                loadOrStore(st, insn, at, size, opc, rd, base + index);
                st.pc = next;
                return;
            }
            if ((insn & 0x0020_0000L) != 0) { // LSE atomics and LDRAA/LDRAB
                throw unsupported(insn, at);
            }
            long imm9 = sx((insn >>> 12) & 0x1FF, 9);
            long address = mode == 1 ? base : base + imm9;
            loadOrStore(st, insn, at, size, opc, rd, address);
            if (mode == 1 || mode == 3) {
                writeSp(st, rn, base + imm9, true);
            }
            st.pc = next;
            return;
            }
            case K_LOAD_LITERAL -> {
            int opc = (int) ((insn >>> 30) & 3);
            long offset = sx((insn >>> 5) & 0x7FFFF, 19) << 2;
            long address = at + offset;
            switch (opc) {
                case 0 -> writeX(st, rd, memory.read32(address), false);
                case 1 -> writeX(st, rd, memory.read64(address), true);
                case 2 -> writeX(st, rd, (int) memory.read32(address), true);
                default -> { /* PRFM: no-op */ }
            }
            st.pc = next;
            return;
            }
            case K_B -> {
            long offset = sx(insn & 0x03FF_FFFFL, 26) << 2;
            if ((insn & 0x8000_0000L) != 0) {
                writeX(st, 30, next, true);
            }
            st.pc = at + offset;
            return;
            }
            case K_BCOND -> {
            int cond = (int) (insn & 0xF);
            long offset = sx((insn >>> 5) & 0x7FFFF, 19) << 2;
            st.pc = conditionHolds(st, cond) ? at + offset : next;
            return;
            }
            case K_CBZ -> {
            boolean nonzero = (insn & 0x0100_0000L) != 0;
            long offset = sx((insn >>> 5) & 0x7FFFF, 19) << 2;
            long value = readX(st, rd, sf);
            boolean taken = nonzero ? value != 0 : value == 0;
            st.pc = taken ? at + offset : next;
            return;
            }
            case K_TBZ -> {
            int bit = (int) ((((insn >>> 31) & 1) << 5) | ((insn >>> 19) & 0x1F));
            boolean nonzero = (insn & 0x0100_0000L) != 0;
            long offset = sx((insn >>> 5) & 0x3FFF, 14) << 2;
            long value = readX(st, rd, sf);
            boolean set = ((value >>> bit) & 1) != 0;
            st.pc = (set == nonzero) ? at + offset : next;
            return;
            }
            case K_BR -> {
            st.pc = readX(st, rn, true);
            return;
            }
            case K_BLR -> {
            long target = readX(st, rn, true);
            writeX(st, 30, next, true);
            st.pc = target;
            return;
            }
            case K_RET -> {
            st.pc = readX(st, rn, true);
            return;
            }
            case K_SVC -> {
            boolean darwin = syscalls.isDarwin();
            long result = syscalls.dispatch(Arch.AARCH64, readX(st, darwin ? 16 : 8, true),
                    readX(st, 0, true), readX(st, 1, true), readX(st, 2, true), readX(st, 3, true),
                    readX(st, 4, true), readX(st, 5, true));
            if (darwin) { // Darwin flags errors in C and returns a positive errno
                st.flagC = SyscallHandler.isError(result);
                result = st.flagC ? -result : result;
            }
            writeX(st, 0, result, true);
            st.pc = next;
            return;
            }
            case K_NOP -> {
            st.pc = next;
            return;
            }
            default -> throw new IllegalStateException();
        }
    }

    private void loadOrStore(State st, long insn, long at, int size, int opc, int rt, long address) {
        if (opc == 0) { // store
            long value = readX(st, rt, size == 3);
            switch (size) {
                case 0 -> memory.write8(address, (int) value);
                case 1 -> memory.write16(address, (int) value);
                case 2 -> memory.write32(address, value);
                case 3 -> memory.write64(address, value);
                default -> throw new IllegalStateException();
            }
            return;
        }
        if (size == 3 && opc >= 2) {
            if (opc == 2) {
                return; // PRFM
            }
            throw unsupported(insn, at);
        }
        long raw = switch (size) {
            case 0 -> memory.read8(address);
            case 1 -> memory.read16(address);
            case 2 -> memory.read32(address);
            case 3 -> memory.read64(address);
            default -> throw new IllegalStateException();
        };
        if (opc == 1) { // zero-extending load
            writeX(st, rt, raw, size == 3);
        } else if (opc == 2) { // signed, 64-bit destination
            writeX(st, rt, sx(raw, 8 << size), true);
        } else { // signed, 32-bit destination
            writeX(st, rt, (int) sx(raw, 8 << size), false);
        }
    }

    private static long mulhu(long a, long b) {
        long hi = Math.multiplyHigh(a, b);
        if (a < 0) {
            hi += b;
        }
        if (b < 0) {
            hi += a;
        }
        return hi;
    }

    private static long extendReg(long value, int option) {
        return switch (option) {
            case 0 -> value & 0xFF;                              // UXTB
            case 1 -> value & 0xFFFF;                            // UXTH
            case 2 -> value & 0xFFFF_FFFFL;                      // UXTW
            case 3 -> value;                                     // UXTX
            case 4 -> (byte) value;                              // SXTB
            case 5 -> (short) value;                             // SXTH
            case 6 -> (int) value;                               // SXTW
            case 7 -> value;                                     // SXTX
            default -> throw new IllegalStateException();
        };
    }
}
