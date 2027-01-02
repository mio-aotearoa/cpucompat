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
        execute(state, at, insnCache.fetch32(memory, at));
    }

    @HostCompilerDirectives.BytecodeInterpreterSwitch
    private void execute(State st, long at, long insn) {
        long next = at + 4;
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
