/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.riscv;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuState;
import com.cpucompat.cpu.InstructionCache;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/**
 * RV64IM interpreter: the base integer instruction set plus multiply/divide.
 * A minimal CSR file (for the official riscv-tests environment) is supported.
 * Compressed 16-bit instructions (RVC), floating point, atomics and privileged
 * state are not implemented.
 */
public final class RiscvCpu extends AbstractCpu {
    /** Guest registers. Regions share the array and work on a copy of the other fields. */
    private static final class State extends CpuState {
        final long[] x;

        State(long[] x) {
            this.x = x;
        }

        void copyFrom(State other) {
            pc = other.pc;
        }
    }

    private final State state = new State(new long[32]);
    private final InstructionCache insnCache = new InstructionCache();
    private final long[] csr = new long[4096];

    public RiscvCpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.RISCV64;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(state.x, 0);
        java.util.Arrays.fill(csr, 0);
        state.pc = entry;
        state.x[2] = stackPointer; // sp
    }

    @Override
    public long register(int index) {
        return state.x[index];
    }

    private void setX(State st, int rd, long value) {
        if (rd != 0) {
            st.x[rd] = value;
        }
    }

    @Override
    public boolean supportsRegions() {
        return true;
    }

    /** Traits of a RISC-V instruction, or -1 if it must be interpreted. */
    static int regionTraits(long insn) {
        return switch ((int) (insn & 0x7F)) {
            case 0x63, 0x67, 0x6F -> RegionInstruction.BRANCH;
            case 0x23 -> RegionInstruction.STORE;
            case 0x73 -> -1; // system instructions are interpreted
            case 0x2F -> -1; // atomics are interpreted
            default -> 0;
        };
    }

    @Override
    public RegionInstruction decodeForRegion(long at) {
        long insn = memory.read32(at);
        int traits = regionTraits(insn);
        if (traits < 0) {
            return null;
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
        execute((State) st, instruction.address, ((RegionInstruction.Word) instruction).word);
    }

    @Override
    public void step() {
        long at = state.pc;
        int half = memory.read16(at);
        if ((half & 3) != 3) {
            long expanded = expandCompressed(half, at);
            if (expanded == 0) {
                throw unsupported(half, at);
            }
            execute(state, at, expanded, 2);
        } else {
            execute(state, at, insnCache.fetch32(memory, at), 4);
        }
    }

    @HostCompilerDirectives.BytecodeInterpreterSwitch
    private void execute(State st, long at, long insn) {
        execute(st, at, insn, 4);
    }

    @HostCompilerDirectives.BytecodeInterpreterSwitch
    private void execute(State st, long at, long insn, int len) {
        long next = at + len;
        int opcode = (int) (insn & 0x7F);
        int rd = (int) (insn >>> 7) & 31;
        int funct3 = (int) (insn >>> 12) & 7;
        int rs1 = (int) (insn >>> 15) & 31;
        int rs2 = (int) (insn >>> 20) & 31;

        switch (opcode) {
            case 0x37 -> { // LUI
                setX(st, rd, (int) (insn & 0xFFFFF000L));
                st.pc = next;
            }
            case 0x17 -> { // AUIPC
                setX(st, rd, at + (int) (insn & 0xFFFFF000L));
                st.pc = next;
            }
            case 0x6F -> { // JAL
                long imm = ((insn >>> 31) << 20)
                        | (((insn >>> 12) & 0xFF) << 12)
                        | (((insn >>> 20) & 1) << 11)
                        | (((insn >>> 21) & 0x3FF) << 1);
                setX(st, rd, next);
                st.pc = at + sx(imm, 21);
            }
            case 0x67 -> { // JALR
                if (funct3 != 0) {
                    throw illegal(insn, at);
                }
                long target = (st.x[rs1] + sx((insn >>> 20) & 0xFFF, 12)) & ~1L;
                setX(st, rd, next);
                st.pc = target;
            }
            case 0x63 -> { // conditional branches
                long imm = ((insn >>> 31) << 12)
                        | (((insn >>> 7) & 1) << 11)
                        | (((insn >>> 25) & 0x3F) << 5)
                        | (((insn >>> 8) & 0xF) << 1);
                long a = st.x[rs1];
                long b = st.x[rs2];
                boolean take = switch (funct3) {
                    case 0 -> a == b;
                    case 1 -> a != b;
                    case 4 -> a < b;
                    case 5 -> a >= b;
                    case 6 -> Long.compareUnsigned(a, b) < 0;
                    case 7 -> Long.compareUnsigned(a, b) >= 0;
                    default -> throw illegal(insn, at);
                };
                st.pc = take ? at + sx(imm, 13) : next;
            }
            case 0x03 -> { // loads
                long address = st.x[rs1] + sx((insn >>> 20) & 0xFFF, 12);
                long value;
                switch (funct3) {
                    case 0 -> value = sx(memory.read8(address), 8);           // LB
                    case 1 -> value = sx(memory.read16(address), 16);         // LH
                    case 2 -> value = (int) memory.read32(address);           // LW
                    case 3 -> value = memory.read64(address);                 // LD
                    case 4 -> value = memory.read8(address);                  // LBU
                    case 5 -> value = memory.read16(address);                 // LHU
                    case 6 -> value = memory.read32(address);                 // LWU
                    default -> throw illegal(insn, at);
                }
                setX(st, rd, value);
                st.pc = next;
            }
            case 0x23 -> { // stores
                long imm = ((insn >>> 25) << 5) | ((insn >>> 7) & 0x1F);
                long address = st.x[rs1] + sx(imm, 12);
                long value = st.x[rs2];
                switch (funct3) {
                    case 0 -> memory.write8(address, (int) value);            // SB
                    case 1 -> memory.write16(address, (int) value);           // SH
                    case 2 -> memory.write32(address, value);                 // SW
                    case 3 -> memory.write64(address, value);                 // SD
                    default -> throw illegal(insn, at);
                }
                st.pc = next;
            }
            case 0x13 -> { // OP-IMM
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                long a = st.x[rs1];
                long result;
                switch (funct3) {
                    case 0 -> result = a + imm;                               // ADDI
                    case 1 -> {                                               // SLLI
                        if ((insn >>> 26) != 0) {
                            throw illegal(insn, at);
                        }
                        result = a << ((insn >>> 20) & 0x3F);
                    }
                    case 2 -> result = a < imm ? 1 : 0;                       // SLTI
                    case 3 -> result = Long.compareUnsigned(a, imm) < 0 ? 1 : 0; // SLTIU
                    case 4 -> result = a ^ imm;                               // XORI
                    case 5 -> {                                               // SRLI / SRAI
                        long funct6 = insn >>> 26;
                        int shamt = (int) ((insn >>> 20) & 0x3F);
                        if (funct6 == 0) {
                            result = a >>> shamt;
                        } else if (funct6 == 0x10) {
                            result = a >> shamt;
                        } else {
                            throw illegal(insn, at);
                        }
                    }
                    case 6 -> result = a | imm;                               // ORI
                    case 7 -> result = a & imm;                               // ANDI
                    default -> throw illegal(insn, at);
                }
                setX(st, rd, result);
                st.pc = next;
            }
            case 0x1B -> { // OP-IMM-32
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                int a = (int) st.x[rs1];
                long funct7 = insn >>> 25;
                int shamt = (int) ((insn >>> 20) & 0x1F);
                int result;
                switch (funct3) {
                    case 0 -> result = (int) (st.x[rs1] + imm);                  // ADDIW
                    case 1 -> {                                               // SLLIW
                        if (funct7 != 0) {
                            throw illegal(insn, at);
                        }
                        result = a << shamt;
                    }
                    case 5 -> {                                               // SRLIW / SRAIW
                        if (funct7 == 0) {
                            result = (int) ((st.x[rs1] & 0xFFFF_FFFFL) >>> shamt);
                        } else if (funct7 == 0x20) {
                            result = a >> shamt;
                        } else {
                            throw illegal(insn, at);
                        }
                    }
                    default -> throw illegal(insn, at);
                }
                setX(st, rd, result);
                st.pc = next;
            }
            case 0x33 -> { // OP
                long a = st.x[rs1];
                long b = st.x[rs2];
                long funct7 = insn >>> 25;
                long result;
                if (funct7 == 0x01) { // M extension
                    result = switch (funct3) {
                        case 0 -> a * b;
                        case 1 -> Math.multiplyHigh(a, b);
                        case 2 -> Math.multiplyHigh(a, b) + (b < 0 ? a : 0);
                        case 3 -> mulhu(a, b);
                        case 4 -> div(a, b);
                        case 5 -> b == 0 ? -1L : Long.divideUnsigned(a, b);
                        case 6 -> rem(a, b);
                        case 7 -> b == 0 ? a : Long.remainderUnsigned(a, b);
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a + b;
                        case 1 -> a << (b & 0x3F);
                        case 2 -> a < b ? 1 : 0;
                        case 3 -> Long.compareUnsigned(a, b) < 0 ? 1 : 0;
                        case 4 -> a ^ b;
                        case 5 -> a >>> (b & 0x3F);
                        case 6 -> a | b;
                        case 7 -> a & b;
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x3F);
                        default -> throw illegal(insn, at);
                    };
                } else {
                    throw illegal(insn, at);
                }
                setX(st, rd, result);
                st.pc = next;
            }
            case 0x3B -> { // OP-32
                int a = (int) st.x[rs1];
                int b = (int) st.x[rs2];
                long funct7 = insn >>> 25;
                int result;
                if (funct7 == 0x01) {
                    result = switch (funct3) {
                        case 0 -> a * b;
                        case 4 -> b == 0 ? -1 : (a == Integer.MIN_VALUE && b == -1) ? a : a / b;
                        case 5 -> b == 0 ? -1
                                : (int) ((a & 0xFFFF_FFFFL) / (b & 0xFFFF_FFFFL));
                        case 6 -> b == 0 ? a : (a == Integer.MIN_VALUE && b == -1) ? 0 : a % b;
                        case 7 -> b == 0 ? a
                                : (int) ((a & 0xFFFF_FFFFL) % (b & 0xFFFF_FFFFL));
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a + b;
                        case 1 -> a << (b & 0x1F);
                        case 5 -> (int) ((a & 0xFFFF_FFFFL) >>> (b & 0x1F));
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x1F);
                        default -> throw illegal(insn, at);
                    };
                } else {
                    throw illegal(insn, at);
                }
                setX(st, rd, result);
                st.pc = next;
            }
            case 0x0F -> st.pc = next; // FENCE / FENCE.I are no-ops for one hart
            case 0x2F -> { // A extension: atomics
                int f3 = (int) ((insn >>> 12) & 7);
                if (f3 != 2 && f3 != 3) {
                    throw illegal(insn, at);
                }
                boolean isWord = f3 == 2;
                long address = st.x[rs1];
                int funct5 = (int) (insn >>> 27);
                long rs2val = st.x[rs2];
                long result;
                if (funct5 == 0b00010) { // LR
                    result = isWord ? (int) memory.read32(address) : memory.read64(address);
                } else if (funct5 == 0b00011) { // SC
                    if (isWord) memory.write32(address, (int) rs2val); else memory.write64(address, rs2val);
                    result = 0;
                } else {
                    long old = isWord ? (int) memory.read32(address) : memory.read64(address);
                    long nv = switch (funct5) {
                        case 0b00001 -> rs2val; // AMOSWAP
                        case 0b00000 -> old + rs2val; // AMOADD
                        case 0b00100 -> old ^ rs2val; // AMOXOR
                        case 0b01100 -> old & rs2val; // AMOAND
                        case 0b01000 -> old | rs2val; // AMOOR
                        case 0b10000 -> (old < rs2val) ? old : rs2val; // AMOMIN
                        case 0b10100 -> (Long.compareUnsigned(old, rs2val) < 0) ? old : rs2val; // AMOMINU
                        case 0b11000 -> (old > rs2val) ? old : rs2val; // AMOMAX
                        case 0b11100 -> (Long.compareUnsigned(old, rs2val) > 0) ? old : rs2val; // AMOMAXU
                        default -> throw illegal(insn, at);
                    };
                    if (isWord) memory.write32(address, (int) nv); else memory.write64(address, nv);
                    result = old;
                }
                setX(st, rd, result);
                st.pc = next;
            }
            case 0x73 -> { // SYSTEM
                if (insn == 0x0000_0073L) { // ECALL
                    long number = st.x[17];
                    long result = syscalls.dispatch(Arch.RISCV64, number,
                            st.x[10], st.x[11], st.x[12], st.x[13], st.x[14], st.x[15]);
                    setX(st, 10, result);
                    st.pc = next;
                } else if (insn == 0x1050_0073L) { // WFI
                    st.pc = next;
                } else if (insn == 0x3020_0073L) { // MRET
                    long mepc = csr[0x341];
                    st.pc = mepc != 0 ? mepc : next;
                } else if (funct3 == 1 || funct3 == 2 || funct3 == 3
                        || funct3 == 5 || funct3 == 6 || funct3 == 7) {
                    execCsr(st, insn, rd, funct3, rs1);
                    st.pc = next;
                } else {
                    throw unsupported(insn, at);
                }
            }
            default -> throw unsupported(insn, at);
        }
    }

    private void execCsr(State st, long insn, int rd, int funct3, int rs1) {
        int csrIndex = (int) ((insn >>> 20) & 0xFFF);
        long old = csrIndex == 0xF14 ? 0 : (csrIndex >= 0xC00 && csrIndex <= 0xC02
                ? 0 : csr[csrIndex]);
        boolean immediate = (funct3 & 4) != 0;
        int kind = funct3 & 3;
        long source = immediate ? rs1 : st.x[rs1];
        boolean writes = kind == 1 || rs1 != 0;
        if (writes) {
            long value = switch (kind) {
                case 1 -> source;
                case 2 -> old | source;
                default -> old & ~source;
            };
            if (csrIndex != 0xF14 && !(csrIndex >= 0xC00 && csrIndex <= 0xC02)) {
                csr[csrIndex] = value;
            }
        }
        setX(st, rd, old);
    }

    private static long div(long a, long b) {
        if (b == 0) {
            return -1;
        }
        if (a == Long.MIN_VALUE && b == -1) {
            return Long.MIN_VALUE;
        }
        return a / b;
    }

    private static long rem(long a, long b) {
        if (b == 0) {
            return a;
        }
        if (a == Long.MIN_VALUE && b == -1) {
            return 0;
        }
        return a % b;
    }

    /**
     * Expands a 16-bit RV64C instruction into the equivalent 32-bit instruction. Returns 0 if
     * the encoding is illegal or reserved, or is a floating-point load or store.
     */
    public static long expandCompressed(int insn, long pc) {
        int rd = bits(insn, 7, 5);
        int rs2 = bits(insn, 2, 5);
        int rdShort = bits(insn, 2, 3) + 8; // rd' and rs2'
        int rs1Short = bits(insn, 7, 3) + 8;
        int imm6 = (bits(insn, 12, 1) << 5) | bits(insn, 2, 5);
        int simm6 = (imm6 << 26) >> 26;
        int wordOffset = (bits(insn, 10, 3) << 3) | (bits(insn, 6, 1) << 2) | (bits(insn, 5, 1) << 6);
        int doubleOffset = (bits(insn, 10, 3) << 3) | (bits(insn, 5, 2) << 6);
        switch ((bits(insn, 0, 2) << 3) | bits(insn, 13, 3)) {
            // Quadrant 0
            case 0b00_000: { // C.ADDI4SPN
                int imm = (bits(insn, 11, 2) << 4) | (bits(insn, 7, 4) << 6)
                        | (bits(insn, 6, 1) << 2) | (bits(insn, 5, 1) << 3);
                return imm == 0 ? 0 : encodeI(0x13, 0, rdShort, 2, imm);
            }
            case 0b00_010: // C.LW
                return encodeI(0x03, 2, rdShort, rs1Short, wordOffset);
            case 0b00_011: // C.LD
                return encodeI(0x03, 3, rdShort, rs1Short, doubleOffset);
            case 0b00_110: // C.SW
                return encodeS(2, rs1Short, rdShort, wordOffset);
            case 0b00_111: // C.SD
                return encodeS(3, rs1Short, rdShort, doubleOffset);
            // Quadrant 1
            case 0b01_000: // C.ADDI, C.NOP
                return encodeI(0x13, 0, rd, rd, simm6);
            case 0b01_001: // C.ADDIW
                return rd == 0 ? 0 : encodeI(0x1B, 0, rd, rd, simm6);
            case 0b01_010: // C.LI
                return encodeI(0x13, 0, rd, 0, simm6);
            case 0b01_011: {
                if (imm6 == 0) {
                    return 0;
                }
                if (rd == 2) { // C.ADDI16SP
                    int imm = (bits(insn, 12, 1) << 9) | (bits(insn, 6, 1) << 4) | (bits(insn, 5, 1) << 6)
                            | (bits(insn, 3, 2) << 7) | (bits(insn, 2, 1) << 5);
                    return encodeI(0x13, 0, 2, 2, (imm << 22) >> 22);
                }
                return 0x37 | ((long) rd << 7) | ((simm6 << 12) & 0xFFFFF000L); // C.LUI
            }
            case 0b01_100:
                switch (bits(insn, 10, 2)) {
                    case 0: // C.SRLI
                        return encodeI(0x13, 5, rs1Short, rs1Short, imm6);
                    case 1: // C.SRAI
                        return encodeI(0x13, 5, rs1Short, rs1Short, 0x400 | imm6);
                    case 2: // C.ANDI
                        return encodeI(0x13, 7, rs1Short, rs1Short, simm6);
                    default:
                        return switch ((bits(insn, 12, 1) << 2) | bits(insn, 5, 2)) {
                            case 0 -> encodeR(0x33, 0, 0x20, rs1Short, rs1Short, rdShort); // C.SUB
                            case 1 -> encodeR(0x33, 4, 0, rs1Short, rs1Short, rdShort); // C.XOR
                            case 2 -> encodeR(0x33, 6, 0, rs1Short, rs1Short, rdShort); // C.OR
                            case 3 -> encodeR(0x33, 7, 0, rs1Short, rs1Short, rdShort); // C.AND
                            case 4 -> encodeR(0x3B, 0, 0x20, rs1Short, rs1Short, rdShort); // C.SUBW
                            case 5 -> encodeR(0x3B, 0, 0, rs1Short, rs1Short, rdShort); // C.ADDW
                            default -> 0;
                        };
                }
            case 0b01_101: { // C.J
                int imm = (bits(insn, 12, 1) << 11) | (bits(insn, 11, 1) << 4) | (bits(insn, 9, 2) << 8)
                        | (bits(insn, 8, 1) << 10) | (bits(insn, 7, 1) << 6) | (bits(insn, 6, 1) << 7)
                        | (bits(insn, 3, 3) << 1) | (bits(insn, 2, 1) << 5);
                imm = (imm << 20) >> 20;
                return 0x6F | ((long) bits(imm, 20, 1) << 31) | ((long) bits(imm, 1, 10) << 21)
                        | ((long) bits(imm, 11, 1) << 20) | ((long) bits(imm, 12, 8) << 12);
            }
            case 0b01_110: // C.BEQZ
            case 0b01_111: { // C.BNEZ
                int imm = (bits(insn, 12, 1) << 8) | (bits(insn, 10, 2) << 3) | (bits(insn, 5, 2) << 6)
                        | (bits(insn, 3, 2) << 1) | (bits(insn, 2, 1) << 5);
                imm = (imm << 23) >> 23;
                return 0x63 | ((long) bits(insn, 13, 1) << 12) | ((long) rs1Short << 15)
                        | ((long) bits(imm, 12, 1) << 31) | ((long) bits(imm, 5, 6) << 25)
                        | ((long) bits(imm, 1, 4) << 8) | ((long) bits(imm, 11, 1) << 7);
            }
            // Quadrant 2
            case 0b10_000: // C.SLLI
                return encodeI(0x13, 1, rd, rd, imm6);
            case 0b10_010: // C.LWSP
                return rd == 0 ? 0 : encodeI(0x03, 2, rd, 2,
                        (bits(insn, 12, 1) << 5) | (bits(insn, 4, 3) << 2) | (bits(insn, 2, 2) << 6));
            case 0b10_011: // C.LDSP
                return rd == 0 ? 0 : encodeI(0x03, 3, rd, 2,
                        (bits(insn, 12, 1) << 5) | (bits(insn, 5, 2) << 3) | (bits(insn, 2, 3) << 6));
            case 0b10_100:
                if (bits(insn, 12, 1) == 0) {
                    if (rs2 != 0) {
                        return encodeR(0x33, 0, 0, rd, 0, rs2); // C.MV
                    }
                    return rd == 0 ? 0 : encodeI(0x67, 0, 0, rd, 0); // C.JR
                }
                if (rs2 != 0) {
                    return encodeR(0x33, 0, 0, rd, rd, rs2); // C.ADD
                }
                return rd == 0 ? 0x00100073L : encodeI(0x67, 0, 1, rd, 0); // C.EBREAK, C.JALR
            case 0b10_110: // C.SWSP
                return encodeS(2, 2, rs2, (bits(insn, 9, 4) << 2) | (bits(insn, 7, 2) << 6));
            case 0b10_111: // C.SDSP
                return encodeS(3, 2, rs2, (bits(insn, 10, 3) << 3) | (bits(insn, 7, 3) << 6));
            default:
                return 0;
        }
    }

    private static int bits(int value, int low, int count) {
        return (value >>> low) & ((1 << count) - 1);
    }

    private static long encodeR(int opcode, int funct3, int funct7, int rd, int rs1, int rs2) {
        return opcode | ((long) rd << 7) | ((long) funct3 << 12) | ((long) rs1 << 15)
                | ((long) rs2 << 20) | ((long) funct7 << 25);
    }

    private static long encodeI(int opcode, int funct3, int rd, int rs1, int imm) {
        return opcode | ((long) rd << 7) | ((long) funct3 << 12) | ((long) rs1 << 15)
                | ((long) (imm & 0xFFF) << 20);
    }

    private static long encodeS(int funct3, int rs1, int rs2, int imm) {
        return 0x23 | ((long) (imm & 0x1F) << 7) | ((long) funct3 << 12) | ((long) rs1 << 15)
                | ((long) rs2 << 20) | ((long) ((imm >>> 5) & 0x7F) << 25);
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
}
