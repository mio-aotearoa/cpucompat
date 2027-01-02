/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.ppc;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuState;
import com.cpucompat.cpu.InstructionCache;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import com.oracle.truffle.api.nodes.ExplodeLoop;

/**
 * Big-endian 32-bit PowerPC interpreter (user mode, Linux system calls).
 * It implements the integer instruction subset used by C compilers: D/X-form
 * arithmetic and logical operations, rotate/mask, compare, branches, loads and
 * stores, SPR access and carry conditions. Floating point, AltiVec, 64-bit
 * instructions and privileged state are not implemented.
 */
public final class PowerPcCpu extends AbstractCpu {
    /** Guest registers. Regions share the array and work on a copy of the other fields. */
    private static final class State extends CpuState {
        final long[] r;
        long lr;
        long ctr;
        long cr;
        long xer;

        State(long[] r) {
            this.r = r;
        }

        void copyFrom(State other) {
            pc = other.pc;
            lr = other.lr;
            ctr = other.ctr;
            cr = other.cr;
            xer = other.xer;
        }
    }

    private final State state = new State(new long[32]);
    private static final long MASK = 0xFFFF_FFFFL;
    private static final int LR = 8;
    private static final int CTR = 9;
    private static final long CA = 0x2000_0000L;
    private static final long CR0_SO = 0x1000_0000L;

    private final InstructionCache insnCache = new InstructionCache();
    private final long[] fp = new long[32];

    public PowerPcCpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.PPC32;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(state.r, 0);
        java.util.Arrays.fill(fp, 0);
        state.pc = entry & MASK;
        state.r[1] = stackPointer & MASK;
        state.lr = 0;
        state.ctr = 0;
        state.cr = 0;
        state.xer = 0;
    }

    @Override
    public long register(int index) {
        return state.r[index];
    }

    private long ra(State st, int field) {
        return field == 0 ? 0 : st.r[field];
    }

    private boolean carry(State st) {
        return (st.xer & CA) != 0;
    }

    private void setCarry(State st, boolean value) {
        if (value) {
            st.xer |= CA;
        } else {
            st.xer &= ~CA;
        }
    }

    private boolean crBit(State st, int bi) {
        return ((st.cr >>> (31 - bi)) & 1) != 0;
    }

    private void setCrField(State st, int bf, long result, int bits) {
        int shift = 28 - 4 * bf;
        long field = 0;
        if (bits == 32) {
            int v = (int) (result & MASK);
            if (v < 0) field |= 0x8;
            if (v > 0) field |= 0x4;
            if (v == 0) field |= 0x2;
        }
        st.cr = (st.cr & ~(0xFL << shift)) | (field << shift);
    }

    private void setCrCompare(State st, int bf, long a, long b, boolean unsigned) {
        int shift = 28 - 4 * bf;
        long field = 0;
        int cmp;
        if (unsigned) {
            cmp = Long.compare(a & MASK, b & MASK);
        } else {
            cmp = Integer.compare((int) a, (int) b);
        }
        if (cmp < 0) field |= 0x8;
        if (cmp > 0) field |= 0x4;
        if (cmp == 0) field |= 0x2;
        st.cr = (st.cr & ~(0xFL << shift)) | (field << shift);
    }

    /** Mask with ones from bit mb to bit me (bit 0 is the most significant), wrapping if mb > me. */
    private static long mask32(int mb, int me) {
        long from = MASK >>> mb;
        long to = (MASK << (31 - me)) & MASK;
        return mb <= me ? from & to : from | to;
    }

    private static long rotateLeft32(long value, int amount) {
        int a = amount & 31;
        if (a == 0) {
            return value & MASK;
        }
        return ((value << a) | (value >>> (32 - a))) & MASK;
    }

    private boolean branchCondition(State st, int bo, int bi) {
        boolean ctrOk = true;
        if ((bo & 0x4) == 0) { // decrement CTR; bit 2 selects zero/nonzero branch
            st.ctr = (st.ctr - 1) & MASK;
            ctrOk = (bo & 0x2) != 0 ? st.ctr == 0 : st.ctr != 0;
        }
        boolean crOk = true;
        if ((bo & 0x10) == 0) {
            boolean bit = crBit(st, bi);
            crOk = (bo & 0x8) != 0 ? bit : !bit;
        }
        return ctrOk && crOk;
    }

    @Override
    public long pcMask() {
        return MASK;
    }

    @Override
    public boolean supportsRegions() {
        return true;
    }

    /** Traits of a PowerPC instruction, or -1 if it must be interpreted. */
    static int regionTraits(long insn) {
        int op = (int) (insn >>> 26);
        int xo = (int) ((insn >>> 1) & 0x3FF);
        return switch (op) {
            case 16, 18 -> RegionInstruction.BRANCH;
            case 19 -> xo == 16 || xo == 528 ? RegionInstruction.BRANCH : 0;
            case 17 -> -1; // system calls are interpreted
            case 36, 37, 38, 39, 44, 45, 47, 52, 53, 54, 55, 62 -> RegionInstruction.STORE;
            // All indexed stores have bit 7 set and end in 20 to 23.
            case 31 -> (xo & 0x80) != 0 && (xo & 0x1C) == 0x14 ? RegionInstruction.STORE : 0;
            default -> 0;
        };
    }

    @Override
    public RegionInstruction decodeForRegion(long at) {
        long insn = memory.read32BE(at);
        int traits = regionTraits(insn);
        if (traits < 0) {
            return null;
        }
        return new RegionInstruction.Word(at, (at + 4) & MASK, traits, insn);
    }

    @Override
    public CpuState enterRegion() {
        State copy = new State(state.r);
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
        execute((State) st, instruction.address, ((RegionInstruction.Word) instruction).word);
    }

    @Override
    public void step() {
        long at = state.pc & MASK;
        execute(state, at, insnCache.fetch32BE(memory, at));
    }

    @HostCompilerDirectives.BytecodeInterpreterSwitch
    private void execute(State st, long at, long insn) {
        st.pc = (at + 4) & MASK;
        int op = (int) (insn >>> 26);
        boolean rc = (insn & 1) != 0;
        switch (op) {
            case 7 -> { // mulli
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16);
                st.r[rt] = (st.r[raField] * imm) & MASK;
            }
            case 8 -> { // subfic
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16);
                long a = st.r[raField];
                st.r[rt] = (imm - a) & MASK;
                setCarry(st, Long.compareUnsigned(imm & MASK, a) >= 0);
            }
            case 10 -> { // cmpli
                int bf = (int) ((insn >>> 23) & 7);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = insn & 0xFFFF;
                setCrCompare(st, bf, st.r[raField], imm, true);
            }
            case 11 -> { // cmpi
                int bf = (int) ((insn >>> 23) & 7);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16);
                setCrCompare(st, bf, st.r[raField], imm, false);
            }
            case 12, 13 -> { // addic / addic.
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16);
                long sum = st.r[raField] + (imm & MASK);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (op == 13) {
                    setCrField(st, 0, st.r[rt], 32);
                }
            }
            case 14 -> { // addi / li
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16);
                st.r[rt] = (ra(st, raField) + imm) & MASK;
            }
            case 15 -> { // addis / lis
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long imm = sx(insn & 0xFFFF, 16) << 16;
                st.r[rt] = (ra(st, raField) + imm) & MASK;
            }
            case 16 -> { // bc
                int bo = (int) ((insn >>> 21) & 31);
                int bi = (int) ((insn >>> 16) & 31);
                long offset = sx(insn & 0xFFFC, 16);
                boolean absolute = (insn & 2) != 0;
                if (branchCondition(st, bo, bi)) {
                    long base = absolute ? 0 : at;
                    st.pc = (base + offset) & MASK;
                }
                if ((insn & 1) != 0) {
                    st.lr = (at + 4) & MASK;
                }
            }
            case 17 -> { // sc
                long result = syscalls.dispatch(Arch.PPC32, st.r[0] & MASK,
                        st.r[3], st.r[4], st.r[5], st.r[6], st.r[7], st.r[8]);
                if (SyscallHandler.isError(result)) { // CR0.SO flags a positive errno
                    st.r[3] = -result;
                    st.cr |= CR0_SO;
                } else {
                    st.r[3] = result & MASK;
                    st.cr &= ~CR0_SO;
                }
            }
            case 18 -> { // b / bl
                long offset = sx(insn & 0x03FF_FFFC, 26);
                boolean absolute = (insn & 2) != 0;
                long base = absolute ? 0 : at;
                st.pc = (base + offset) & MASK;
                if ((insn & 1) != 0) {
                    st.lr = (at + 4) & MASK;
                }
            }
            case 19 -> stepXl(st, insn, at);
            case 20, 21, 23 -> { // rlwimi / rlwinm / rlwnm
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                int shift;
                if (op == 23) {
                    int rb = (int) ((insn >>> 11) & 31);
                    shift = (int) (st.r[rb] & 31);
                } else {
                    shift = (int) ((insn >>> 11) & 31);
                }
                int mb = (int) ((insn >>> 6) & 31);
                int me = (int) ((insn >>> 1) & 31);
                long mask = mask32(mb, me);
                long rotated = rotateLeft32(st.r[rs], shift);
                long result;
                if (op == 20) {
                    result = (st.r[raField] & ~mask) | (rotated & mask);
                } else {
                    result = rotated & mask;
                }
                st.r[raField] = result & MASK;
                if (rc) {
                    setCrField(st, 0, st.r[raField], 32);
                }
            }
            case 24 -> { // ori
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] | (insn & 0xFFFF)) & MASK;
            }
            case 25 -> { // oris
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] | ((insn & 0xFFFF) << 16)) & MASK;
            }
            case 26 -> { // xori
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] ^ (insn & 0xFFFF)) & MASK;
            }
            case 27 -> { // xoris
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] ^ ((insn & 0xFFFF) << 16)) & MASK;
            }
            case 28 -> { // andi.
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] & (insn & 0xFFFF)) & MASK;
                setCrField(st, 0, st.r[raField], 32);
            }
            case 29 -> { // andis.
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                st.r[raField] = (st.r[rs] & ((insn & 0xFFFF) << 16)) & MASK;
                setCrField(st, 0, st.r[raField], 32);
            }
            case 31 -> stepX(st, insn, at, rc);
            case 32 -> { // lwz
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read32BE(address);
            }
            case 33 -> { // lwzu
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read32BE(address);
                if (raField != 0) st.r[raField] = address;
            }
            case 34 -> { // lbz
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read8(address);
            }
            case 35 -> { // lbzu
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read8(address);
                if (raField != 0) st.r[raField] = address;
            }
            case 36 -> { // stw
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write32BE(address, st.r[rs]);
            }
            case 37 -> { // stwu
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write32BE(address, st.r[rs]);
                if (raField != 0) st.r[raField] = address;
            }
            case 38 -> { // stb
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write8(address, (int) st.r[rs]);
            }
            case 39 -> { // stbu
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write8(address, (int) st.r[rs]);
                if (raField != 0) st.r[raField] = address;
            }
            case 40 -> { // lhz
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read16BE(address);
            }
            case 41 -> { // lhzu
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = memory.read16BE(address);
                if (raField != 0) st.r[raField] = address;
            }
            case 42 -> { // lha
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = sx(memory.read16BE(address), 16) & MASK;
            }
            case 43 -> { // lhau
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                st.r[rt] = sx(memory.read16BE(address), 16) & MASK;
                if (raField != 0) st.r[raField] = address;
            }
            case 44 -> { // sth
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write16BE(address, (int) st.r[rs]);
            }
            case 45 -> { // sthu
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write16BE(address, (int) st.r[rs]);
                if (raField != 0) st.r[raField] = address;
            }
            case 46, 47 -> transferMultiple(st, insn, op == 46); // lmw / stmw
            case 48 -> { // lfs
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                fp[rt] = memory.read32BE(address);
            }
            case 50 -> { // lfd
                int rt = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                fp[rt] = memory.read64BE(address);
            }
            case 52 -> { // stfs
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write32BE(address, fp[rs]);
            }
            case 54 -> { // stfd
                int rs = (int) ((insn >>> 21) & 31);
                int raField = (int) ((insn >>> 16) & 31);
                long address = (ra(st, raField) + sx(insn & 0xFFFF, 16)) & MASK;
                memory.write64BE(address, fp[rs]);
            }
            default -> throw new CpuException(String.format(
                    "unsupported PowerPC instruction 0x%08x at 0x%x", insn & MASK, at));
        }
    }

    @ExplodeLoop
    private void transferMultiple(State st, long insn, boolean load) {
        long address = ra(st, (int) ((insn >>> 16) & 31)) + sx(insn & 0xFFFF, 16);
        for (int reg = (int) ((insn >>> 21) & 31); reg < 32; reg++) {
            if (load) {
                st.r[reg] = memory.read32BE(address & MASK);
            } else {
                memory.write32BE(address & MASK, st.r[reg]);
            }
            address += 4;
        }
    }

    private void stepXl(State st, long insn, long at) {
        int bo = (int) ((insn >>> 21) & 31);
        int bi = (int) ((insn >>> 16) & 31);
        int xoField = (int) ((insn >>> 1) & 0x3FF);
        if (xoField == 0) { // mcrf
            int bf = (int) ((insn >>> 23) & 7);
            int bfa = (int) ((insn >>> 18) & 7);
            int srcShift = 28 - 4 * bfa;
            int dstShift = 28 - 4 * bf;
            long field = (st.cr >>> srcShift) & 0xFL;
            st.cr = (st.cr & ~(0xFL << dstShift)) | (field << dstShift);
            return;
        }
        if (xoField == 150) { // isync
            return;
        }
        if (xoField == 33 || xoField == 129 || xoField == 193 || xoField == 225 || xoField == 257
                || xoField == 289 || xoField == 417 || xoField == 449) { // CR logical
            int bt = (int) ((insn >>> 21) & 0x1F);
            int ba = (int) ((insn >>> 16) & 0x1F);
            int bb = (int) ((insn >>> 11) & 0x1F);
            boolean a = crBit(st, ba);
            boolean b = crBit(st, bb);
            boolean result = switch (xoField) {
                case 33 -> !(a | b);          // crnor
                case 129 -> a & !b;           // crandc
                case 193 -> a ^ b;            // crxor
                case 225 -> !(a & b);         // crnand
                case 257 -> a & b;            // crand
                case 289 -> !(a ^ b);         // creqv
                case 417 -> a | !b;           // crorc
                default -> a | b;             // cror
            };
            int shift = 31 - bt;
            st.cr = (st.cr & ~(1L << shift)) | (result ? (1L << shift) : 0);
            return;
        }
        if (xoField == 16 || xoField == 528) { // bclr / bcctr
            long target = xoField == 528 ? st.ctr : st.lr;
            if (branchCondition(st, bo, bi)) {
                st.pc = target & MASK & ~3L;
            }
            if ((insn & 1) != 0) {
                st.lr = (at + 4) & MASK;
            }
            return;
        }
        throw new CpuException(String.format(
                "unsupported PowerPC instruction 0x%08x at 0x%x", insn & MASK, at));
    }

    private void stepX(State st, long insn, long at, boolean rc) {
        int rt = (int) ((insn >>> 21) & 31);
        int raField = (int) ((insn >>> 16) & 31);
        int rb = (int) ((insn >>> 11) & 31);
        int xo = (int) ((insn >>> 1) & 0x3FF);
        switch (xo) {
            case 0 -> { // cmp
                int bf = (int) ((insn >>> 23) & 7);
                setCrCompare(st, bf, st.r[raField], st.r[rb], false);
            }
            case 32 -> { // cmpl
                int bf = (int) ((insn >>> 23) & 7);
                setCrCompare(st, bf, st.r[raField], st.r[rb], true);
            }
            case 8 -> { // subfc
                long a = st.r[raField] & MASK;
                long b = st.r[rb] & MASK;
                st.r[rt] = (b - a) & MASK;
                setCarry(st, Long.compareUnsigned(b, a) >= 0);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 10 -> { // addc
                long sum = (st.r[raField] & MASK) + (st.r[rb] & MASK);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 40 -> { // subf
                st.r[rt] = ((st.r[rb] & MASK) - (st.r[raField] & MASK)) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 138 -> { // adde
                long sum = (st.r[raField] & MASK) + (st.r[rb] & MASK) + (carry(st) ? 1 : 0);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 202 -> { // addze
                long sum = (st.r[raField] & MASK) + (carry(st) ? 1 : 0);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 234 -> { // addme
                long sum = st.r[raField] + MASK + (carry(st) ? 1 : 0);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 232 -> { // subfme
                long sum = (~st.r[raField] & MASK) + MASK + (carry(st) ? 1 : 0);
                st.r[rt] = sum & MASK;
                setCarry(st, sum > MASK);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 200 -> { // subfze
                long a = st.r[raField] & MASK;
                long borrow = carry(st) ? 0 : 1;
                long diff = -a - borrow;
                st.r[rt] = diff & MASK;
                setCarry(st, diff >= 0);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 136 -> { // subfe
                long a = st.r[raField] & MASK;
                long b = st.r[rb] & MASK;
                long borrow = carry(st) ? 0 : 1;
                long diff = b - a - borrow;
                st.r[rt] = diff & MASK;
                setCarry(st, diff >= 0);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 104 -> { // neg
                long a = st.r[raField] & MASK;
                st.r[rt] = (-a) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 266 -> { // add
                st.r[rt] = ((st.r[raField] & MASK) + (st.r[rb] & MASK)) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 28 -> { // and
                st.r[raField] = st.r[rt] & st.r[rb];
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 60 -> { // andc
                st.r[raField] = st.r[rt] & ~st.r[rb];
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 124 -> { // nor
                st.r[raField] = ~(st.r[rt] | st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 284 -> { // eqv
                st.r[raField] = ~(st.r[rt] ^ st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 316 -> { // xor
                st.r[raField] = st.r[rt] ^ st.r[rb];
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 412 -> { // orc
                st.r[raField] = (st.r[rt] | ~st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 444 -> { // or
                st.r[raField] = st.r[rt] | st.r[rb];
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 476 -> { // nand
                st.r[raField] = ~(st.r[rt] & st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 24 -> { // slw
                int count = (int) (st.r[rb] & 63);
                st.r[raField] = count >= 32 ? 0 : (st.r[rt] << count) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 536 -> { // srw
                int count = (int) (st.r[rb] & 63);
                st.r[raField] = count >= 32 ? 0 : (st.r[rt] & MASK) >>> count;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 792 -> { // sraw
                int count = (int) (st.r[rb] & 63);
                int v = (int) st.r[rt];
                long shifted = (long) v >> count;
                setCarry(st, v < 0 && (shifted << count) != v);
                st.r[raField] = shifted & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 824 -> { // srawi
                int count = (int) ((insn >>> 11) & 31);
                int v = (int) st.r[rt];
                st.r[raField] = (v >> count) & MASK;
                setCarry(st, v < 0 && ((v >> count) << count) != v);
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 235 -> { // mullw
                st.r[rt] = ((int) st.r[raField] * (int) st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 75 -> { // mulhw
                long product = (long) (int) st.r[raField] * (int) st.r[rb];
                st.r[rt] = (product >> 32) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 11 -> { // mulhwu
                st.r[rt] = unsignedHigh(st.r[raField], st.r[rb]) & MASK;
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 491 -> { // divw
                int divisor = (int) st.r[rb];
                int dividend = (int) st.r[raField];
                if (divisor == 0) {
                    st.r[rt] = 0;
                } else if (dividend == Integer.MIN_VALUE && divisor == -1) {
                    st.r[rt] = (long) Integer.MIN_VALUE & MASK;
                } else {
                    st.r[rt] = (dividend / divisor) & MASK;
                }
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 459 -> { // divwu
                long divisor = st.r[rb] & MASK;
                st.r[rt] = divisor == 0 ? 0 : Long.divideUnsigned(st.r[raField] & MASK, divisor);
                if (rc) setCrField(st, 0, st.r[rt], 32);
            }
            case 19 -> { // mfcr
                st.r[rt] = st.cr & MASK;
            }
            case 144 -> { // mtcrf
                int fxm = (int) ((insn >>> 12) & 0xFF);
                for (int i = 0; i < 8; i++) {
                    if ((fxm & (0x80 >>> i)) != 0) {
                        int shift = 28 - 4 * i;
                        long mask = 0xFL << shift;
                        st.cr = (st.cr & ~mask) | (st.r[rt] & mask);
                    }
                }
            }
            case 339 -> { // mfspr
                int spr = sprs(insn);
                st.r[rt] = switch (spr) {
                    case LR -> st.lr & MASK;
                    case CTR -> st.ctr & MASK;
                    case 1 -> st.xer & MASK;
                    default -> throw new CpuException("unsupported PowerPC SPR " + spr);
                };
            }
            case 467 -> { // mtspr
                int spr = sprs(insn);
                switch (spr) {
                    case LR -> st.lr = st.r[rt] & MASK;
                    case CTR -> st.ctr = st.r[rt] & MASK;
                    case 1 -> st.xer = st.r[rt] & MASK;
                    default -> throw new CpuException("unsupported PowerPC SPR " + spr);
                }
            }
            case 23 -> { // lwzx
                st.r[rt] = memory.read32BE((ra(st, raField) + st.r[rb]) & MASK);
            }
            case 55 -> { // lwzux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                st.r[rt] = memory.read32BE(address);
                if (raField != 0 && raField != rt) st.r[raField] = address;
            }
            case 87 -> { // lbzx
                st.r[rt] = memory.read8((ra(st, raField) + st.r[rb]) & MASK);
            }
            case 119 -> { // lbzux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                st.r[rt] = memory.read8(address);
                if (raField != 0 && raField != rt) st.r[raField] = address;
            }
            case 151 -> { // stwx
                memory.write32BE((ra(st, raField) + st.r[rb]) & MASK, st.r[rt]);
            }
            case 183 -> { // stwux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                memory.write32BE(address, st.r[rt]);
                if (raField != 0) st.r[raField] = address;
            }
            case 215 -> { // stbx
                memory.write8((ra(st, raField) + st.r[rb]) & MASK, (int) st.r[rt]);
            }
            case 247 -> { // stbux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                memory.write8(address, (int) st.r[rt]);
                if (raField != 0) st.r[raField] = address;
            }
            case 279 -> { // lhzx
                st.r[rt] = memory.read16BE((ra(st, raField) + st.r[rb]) & MASK);
            }
            case 311 -> { // lhzux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                st.r[rt] = memory.read16BE(address);
                if (raField != 0 && raField != rt) st.r[raField] = address;
            }
            case 343 -> { // lhax
                st.r[rt] = sx(memory.read16BE((ra(st, raField) + st.r[rb]) & MASK), 16) & MASK;
            }
            case 375 -> { // lhaux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                st.r[rt] = sx(memory.read16BE(address), 16) & MASK;
                if (raField != 0 && raField != rt) st.r[raField] = address;
            }
            case 407 -> { // sthx
                memory.write16BE((ra(st, raField) + st.r[rb]) & MASK, (int) st.r[rt]);
            }
            case 439 -> { // sthux
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                memory.write16BE(address, (int) st.r[rt]);
                if (raField != 0) st.r[raField] = address;
            }
            case 534 -> { // lwbrx
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                st.r[rt] = Integer.reverseBytes((int) memory.read32BE(address)) & MASK;
            }
            case 790 -> { // lhbrx
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                int v = memory.read16BE(address);
                st.r[rt] = ((v & 0xFF) << 8 | (v >>> 8)) & MASK;
            }
            case 662 -> { // stwbrx
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                memory.write32BE(address, Integer.reverseBytes((int) st.r[rt]));
            }
            case 918 -> { // sthbrx
                long address = (ra(st, raField) + st.r[rb]) & MASK;
                int v = (int) st.r[rt];
                memory.write16BE(address, ((v & 0xFF) << 8) | ((v >>> 8) & 0xFF));
            }
            case 598, 854 -> { // sync / eieio
                // no-op
            }
            case 954 -> { // extsb
                st.r[raField] = sx(st.r[rt] & 0xFF, 8) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 922 -> { // extsh
                st.r[raField] = sx(st.r[rt] & 0xFFFF, 16) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            case 26 -> { // cntlzw
                st.r[raField] = Integer.numberOfLeadingZeros((int) st.r[rt]) & MASK;
                if (rc) setCrField(st, 0, st.r[raField], 32);
            }
            default -> throw new CpuException(String.format(
                    "unsupported PowerPC instruction 0x%08x at 0x%x", insn & MASK, at));
        }
    }

    private static int sprs(long insn) {
        return (int) ((((insn >>> 11) & 0x1F) << 5) | ((insn >>> 16) & 0x1F));
    }

    private static long unsignedHigh(long a, long b) {
        return ((a & MASK) * (b & MASK)) >>> 32;
    }
}
