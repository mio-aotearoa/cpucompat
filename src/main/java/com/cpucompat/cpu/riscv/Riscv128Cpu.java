/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.riscv;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.InstructionCache;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.math.BigInteger;
import java.util.Arrays;

/**
 * RV128I integer interpreter with 128-bit registers.
 *
 * <p>There is no official ELF class or Linux ABI for RISC-V 128. To select
 * this core, use an ELF64 executable with e_machine 243 and the custom
 * {@link Arch#RISCV128_ELF_FLAG} bit set in e_flags. Guest pointers use the
 * low 64 bits of the register, because the guest memory is 64-bit addressed.
 * Loads narrower than 128 bits sign/zero extend to 128 bits, and stores write
 * the low part of the register.
 */
public final class Riscv128Cpu extends AbstractCpu {
    private static final BigInteger MOD = BigInteger.ONE.shiftLeft(128);
    private static final BigInteger MASK64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    private final BigInteger[] x = new BigInteger[32];
    private final InstructionCache insnCache = new InstructionCache();
    private final BigInteger[] csr = new BigInteger[4096];

    public Riscv128Cpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.RISCV128;
    }

    @Override
    public void init(long entry, long stackPointer) {
        Arrays.fill(x, BigInteger.ZERO);
        Arrays.fill(csr, BigInteger.ZERO);
        pc = entry;
        x[2] = BigInteger.valueOf(stackPointer).and(MASK64);
    }

    @Override
    public long register(int index) {
        return x[index].longValue();
    }

    /** Returns the full unsigned 128-bit register value. */
    public BigInteger register128(int index) {
        return x[index];
    }

    private static BigInteger wrap(BigInteger value) {
        return value.mod(MOD);
    }

    private static BigInteger signed(BigInteger value) {
        return value.testBit(127) ? value.subtract(MOD) : value;
    }

    private static BigInteger u(long value) {
        return wrap(BigInteger.valueOf(value));
    }

    private void setX(int rd, BigInteger value) {
        if (rd != 0) {
            x[rd] = wrap(value);
        }
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        long at = pc;
        long insn = insnCache.fetch32(memory, at);
        long next = at + 4;
        int opcode = (int) (insn & 0x7F);
        int rd = (int) (insn >>> 7) & 31;
        int funct3 = (int) (insn >>> 12) & 7;
        int rs1 = (int) (insn >>> 15) & 31;
        int rs2 = (int) (insn >>> 20) & 31;

        switch (opcode) {
            case 0x37 -> { // LUI
                setX(rd, signed(wrap(BigInteger.valueOf((int) (insn & 0xFFFFF000L)))));
                pc = next;
            }
            case 0x17 -> { // AUIPC
                setX(rd, BigInteger.valueOf(at)
                        .add(signed(wrap(BigInteger.valueOf((int) (insn & 0xFFFFF000L))))));
                pc = next;
            }
            case 0x6F -> { // JAL
                long imm = ((insn >>> 31) << 20)
                        | (((insn >>> 12) & 0xFF) << 12)
                        | (((insn >>> 20) & 1) << 11)
                        | (((insn >>> 21) & 0x3FF) << 1);
                setX(rd, u(next));
                pc = at + sx(imm, 21);
            }
            case 0x67 -> { // JALR
                if (funct3 != 0) {
                    throw illegal(insn, at);
                }
                BigInteger target = x[rs1].add(BigInteger.valueOf(sx((insn >>> 20) & 0xFFF, 12)))
                        .subtract(BigInteger.ONE).andNot(BigInteger.ONE);
                setX(rd, u(next));
                pc = target.longValue();
            }
            case 0x63 -> { // conditional branches
                long imm = ((insn >>> 31) << 12)
                        | (((insn >>> 7) & 1) << 11)
                        | (((insn >>> 25) & 0x3F) << 5)
                        | (((insn >>> 8) & 0xF) << 1);
                BigInteger a = x[rs1];
                BigInteger b = x[rs2];
                boolean take = switch (funct3) {
                    case 0 -> a.equals(b);
                    case 1 -> !a.equals(b);
                    case 4 -> signed(a).compareTo(signed(b)) < 0;
                    case 5 -> signed(a).compareTo(signed(b)) >= 0;
                    case 6 -> a.compareTo(b) < 0;
                    case 7 -> a.compareTo(b) >= 0;
                    default -> throw illegal(insn, at);
                };
                pc = take ? at + sx(imm, 13) : next;
            }
            case 0x03 -> { // loads
                long address = x[rs1].longValue() + sx((insn >>> 20) & 0xFFF, 12);
                BigInteger value;
                switch (funct3) {
                    case 0 -> value = BigInteger.valueOf(sx(memory.read8(address), 8));
                    case 1 -> value = BigInteger.valueOf(sx(memory.read16(address), 16));
                    case 2 -> value = BigInteger.valueOf((int) memory.read32(address));
                    case 3 -> value = BigInteger.valueOf(memory.read64(address));
                    case 4 -> value = BigInteger.valueOf(memory.read8(address));
                    case 5 -> value = BigInteger.valueOf(memory.read16(address));
                    case 6 -> value = BigInteger.valueOf(memory.read32(address));
                    default -> throw illegal(insn, at);
                }
                setX(rd, value);
                pc = next;
            }
            case 0x23 -> { // stores
                long imm = ((insn >>> 25) << 5) | ((insn >>> 7) & 0x1F);
                long address = x[rs1].longValue() + sx(imm, 12);
                long value = x[rs2].longValue();
                switch (funct3) {
                    case 0 -> memory.write8(address, (int) value);
                    case 1 -> memory.write16(address, (int) value);
                    case 2 -> memory.write32(address, value);
                    case 3 -> memory.write64(address, value);
                    default -> throw illegal(insn, at);
                }
                pc = next;
            }
            case 0x13 -> { // OP-IMM
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                BigInteger a = x[rs1];
                BigInteger result;
                switch (funct3) {
                    case 0 -> result = a.add(BigInteger.valueOf(imm));
                    case 1 -> {
                        if ((insn >>> 27) != 0) {
                            throw illegal(insn, at);
                        }
                        result = a.shiftLeft((int) ((insn >>> 20) & 0x7F));
                    }
                    case 2 -> result = signed(a).compareTo(BigInteger.valueOf(imm)) < 0
                            ? BigInteger.ONE : BigInteger.ZERO;
                    case 3 -> result = a.compareTo(wrap(BigInteger.valueOf(imm))) < 0
                            ? BigInteger.ONE : BigInteger.ZERO;
                    case 4 -> result = a.xor(wrap(BigInteger.valueOf(imm)));
                    case 5 -> {
                        long funct5 = insn >>> 27;
                        int shamt = (int) ((insn >>> 20) & 0x7F);
                        if (funct5 == 0) {
                            result = a.shiftRight(shamt);
                        } else if (funct5 == 0x08) {
                            result = signed(a).shiftRight(shamt);
                        } else {
                            throw illegal(insn, at);
                        }
                    }
                    case 6 -> result = a.or(wrap(BigInteger.valueOf(imm)));
                    case 7 -> result = a.and(wrap(BigInteger.valueOf(imm)));
                    default -> throw illegal(insn, at);
                }
                setX(rd, result);
                pc = next;
            }
            case 0x33 -> { // OP
                BigInteger a = x[rs1];
                BigInteger b = x[rs2];
                long funct7 = insn >>> 25;
                BigInteger result;
                if (funct7 == 0x01) {
                    result = switch (funct3) {
                        case 0 -> a.multiply(b);
                        case 1 -> a.multiply(b).shiftRight(128);
                        case 2 -> a.multiply(signed(b)).shiftRight(128);
                        case 3 -> a.multiply(b).shiftRight(128);
                        case 4 -> b.equals(BigInteger.ZERO) ? BigInteger.valueOf(-1) : div(a, b);
                        case 5 -> b.equals(BigInteger.ZERO) ? BigInteger.valueOf(-1) : a.divide(b);
                        case 6 -> b.equals(BigInteger.ZERO) ? a : rem(a, b);
                        case 7 -> b.equals(BigInteger.ZERO) ? a : a.mod(b);
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a.add(b);
                        case 1 -> a.shiftLeft((int) (b.longValue() & 0x7F));
                        case 2 -> signed(a).compareTo(signed(b)) < 0 ? BigInteger.ONE : BigInteger.ZERO;
                        case 3 -> a.compareTo(b) < 0 ? BigInteger.ONE : BigInteger.ZERO;
                        case 4 -> a.xor(b);
                        case 5 -> a.shiftRight((int) (b.longValue() & 0x7F));
                        case 6 -> a.or(b);
                        case 7 -> a.and(b);
                        default -> throw illegal(insn, at);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a.subtract(b);
                        case 5 -> signed(a).shiftRight((int) (b.longValue() & 0x7F));
                        default -> throw illegal(insn, at);
                    };
                } else {
                    throw illegal(insn, at);
                }
                setX(rd, result);
                pc = next;
            }
            case 0x0F -> pc = next; // FENCE / FENCE.I
            case 0x73 -> { // SYSTEM
                if (insn == 0x0000_0073L) { // ECALL
                    long number = x[17].longValue();
                    long result = syscalls.dispatch(Arch.RISCV128, number,
                            x[10].longValue(), x[11].longValue(), x[12].longValue(),
                            x[13].longValue(), x[14].longValue(), x[15].longValue());
                    setX(10, BigInteger.valueOf(result));
                    pc = next;
                } else if (insn == 0x1050_0073L) { // WFI
                    pc = next;
                } else if (funct3 == 1 || funct3 == 2 || funct3 == 3
                        || funct3 == 5 || funct3 == 6 || funct3 == 7) {
                    execCsr(insn, rd, funct3, rs1);
                    pc = next;
                } else {
                    throw unsupported(insn, at);
                }
            }
            default -> throw unsupported(insn, at);
        }
    }

    private void execCsr(long insn, int rd, int funct3, int rs1) {
        int csrIndex = (int) ((insn >>> 20) & 0xFFF);
        BigInteger old = csrIndex == 0xF14 || (csrIndex >= 0xC00 && csrIndex <= 0xC02)
                ? BigInteger.ZERO : csr[csrIndex];
        boolean immediate = (funct3 & 4) != 0;
        int kind = funct3 & 3;
        BigInteger source = immediate ? BigInteger.valueOf(rs1) : x[rs1];
        boolean writes = kind == 1 || rs1 != 0;
        if (writes) {
            BigInteger value = switch (kind) {
                case 1 -> source;
                case 2 -> old.or(source);
                default -> old.andNot(source);
            };
            csr[csrIndex] = wrap(value);
        }
        setX(rd, old);
    }

    private static BigInteger div(BigInteger a, BigInteger b) {
        BigInteger da = signed(a);
        BigInteger db = signed(b);
        if (db.signum() == 0) {
            return BigInteger.valueOf(-1);
        }
        if (da.equals(MOD.shiftRight(1).negate()) && db.equals(BigInteger.valueOf(-1))) {
            return da;
        }
        return da.divide(db);
    }

    private static BigInteger rem(BigInteger a, BigInteger b) {
        BigInteger da = signed(a);
        BigInteger db = signed(b);
        if (db.signum() == 0) {
            return a;
        }
        if (da.equals(MOD.shiftRight(1).negate()) && db.equals(BigInteger.valueOf(-1))) {
            return BigInteger.ZERO;
        }
        return da.remainder(db);
    }
}
