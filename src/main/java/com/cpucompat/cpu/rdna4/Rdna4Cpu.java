/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.rdna4;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.util.Arrays;

/**
 * Wave32 integer subset of the AMD RDNA 4 instruction set.
 *
 * <p>Implemented: SOP1, SOP2, SOPK, SOPC, SOPP, VOP1, VOP2, VOP3, VOPC, SMEM
 * scalar loads, and VDS data-share loads/stores. Vector instructions run on 32
 * lanes with a 32-bit EXEC mask. All integer registers are 32 bits. The core
 * starts with EXEC = 0xFFFFFFFF and stores the initial stack pointer in the
 * 64-bit SGPR pair s30:s31.
 *
 * <p>RDNA 4 has no Linux user-mode ABI, so this core loads a flat {@code RDNA}
 * image. System calls use a project extension: the reserved SOPP opcode 63 is
 * treated as {@code S_SYSCALL}, with the asm-generic Linux call number and
 * arguments in s0 through s6 and the result in s0. {@code S_ENDPGM} exits with
 * the low 8 bits of s0 as the status code. Floating point, 64-bit vector
 * integer operations, matrix/WMMA, texture, buffer/image memory, atomics, DPP
 * and SDWA modifiers, wave64, and privileged instructions are not implemented.
 */
public final class Rdna4Cpu extends AbstractCpu {
    private static final int LANES = 32;
    private static final int SGPRS = 106;
    private static final int VGPRS = 256;
    private static final int SGPR_NULL = 124;
    private static final int SGPR_M0 = 125;
    private static final int SGPR_EXEC_LO = 126;
    private static final int SGPR_EXEC_HI = 127;
    private static final int SOPP_SYSCALL = 63;

    private final int[] s = new int[SGPRS];
    private final int[] ttmp = new int[16];
    private final int[][] v = new int[VGPRS][LANES];
    private int vccLo;
    private int vccHi;
    private int execLo;
    private int execHi;
    private int scc;
    private int m0;

    public Rdna4Cpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.RDNA4;
    }

    @Override
    public void init(long entry, long stackPointer) {
        Arrays.fill(s, 0);
        Arrays.fill(ttmp, 0);
        for (int[] lane : v) {
            Arrays.fill(lane, 0);
        }
        vccLo = 0;
        vccHi = 0;
        execLo = 0xFFFF_FFFF;
        execHi = 0;
        scc = 0;
        m0 = 0;
        pc = entry;
        s[30] = (int) stackPointer;
        s[31] = (int) (stackPointer >>> 32);
    }

    @Override
    public long register(int index) {
        if (index >= 0 && index < SGPRS) {
            return s[index] & 0xFFFF_FFFFL;
        }
        if (index == 106) {
            return vccLo & 0xFFFF_FFFFL;
        }
        if (index == 107) {
            return vccHi & 0xFFFF_FFFFL;
        }
        if (index >= 108 && index < 124) {
            return ttmp[index - 108] & 0xFFFF_FFFFL;
        }
        if (index == SGPR_NULL) {
            return 0;
        }
        if (index == SGPR_M0) {
            return m0 & 0xFFFF_FFFFL;
        }
        if (index == SGPR_EXEC_LO) {
            return execLo & 0xFFFF_FFFFL;
        }
        if (index == SGPR_EXEC_HI) {
            return execHi & 0xFFFF_FFFFL;
        }
        throw new IllegalArgumentException("RDNA 4 register index " + index);
    }

    /** Returns a vector register value for one lane. */
    public int vgpr(int reg, int lane) {
        return v[reg][lane];
    }

    public int scc() {
        return scc;
    }

    public int execMask() {
        return execLo;
    }

    private static long ulong(int value) {
        return value & 0xFFFF_FFFFL;
    }

    private static int sx(int value, int bits) {
        int shift = 32 - bits;
        return (value << shift) >> shift;
    }

    private static int sext24(int value) {
        return (value << 8) >> 8;
    }

    private static int bitReverse(int value) {
        return Integer.reverse(value);
    }

    private static int countLeadingZeros(int value) {
        return value == 0 ? -1 : Integer.numberOfLeadingZeros(value);
    }

    private static int countTrailingZeros(int value) {
        return value == 0 ? -1 : Integer.numberOfTrailingZeros(value);
    }

    private static int leadingSignBits(int value) {
        if (value == 0 || value == -1) {
            return -1;
        }
        int sign = value >>> 31;
        int count = 0;
        for (int bit = 30; bit >= 0; bit--) {
            if (((value >>> bit) & 1) != sign) {
                break;
            }
            count++;
        }
        return count;
    }

    private static int bitfieldMask(int width, int offset) {
        int w = width & 31;
        if (w == 0) {
            return 0;
        }
        return (0xFFFF_FFFF >>> (32 - w)) << (offset & 31);
    }

    private static int bitfieldExtractUnsigned(int value, int shift, int width) {
        int w = width & 31;
        if (w == 0) {
            return 0;
        }
        return (value >>> (shift & 31)) & (0xFFFF_FFFF >>> (32 - w));
    }

    private static int bitfieldExtractSigned(int value, int shift, int width) {
        int w = width & 31;
        if (w == 0) {
            return 0;
        }
        int result = bitfieldExtractUnsigned(value, shift, w);
        if (w < 32 && ((result >>> (w - 1)) & 1) != 0) {
            result |= -1 << w;
        }
        return result;
    }

    private int scalar(int code, int literal) {
        if (code >= 0 && code < SGPRS) {
            return s[code];
        }
        switch (code) {
            case 106:
                return vccLo;
            case 107:
                return vccHi;
            case SGPR_NULL:
                return 0;
            case SGPR_M0:
                return m0;
            case SGPR_EXEC_LO:
                return execLo;
            case SGPR_EXEC_HI:
                return execHi;
            case 128:
                return 0;
            case 253:
                return scc;
            case 255:
                return literal;
            case 254:
                throw new CpuException("unsupported RDNA 4 64-bit literal at pc 0x"
                        + Long.toHexString(pc));
            default:
                break;
        }
        if (code >= 108 && code < 124) {
            return ttmp[code - 108];
        }
        if (code >= 129 && code <= 192) {
            return code - 128;
        }
        if (code >= 193 && code <= 208) {
            return -(code - 192);
        }
        switch (code) {
            case 240:
                return Float.floatToRawIntBits(0.5f);
            case 241:
                return Float.floatToRawIntBits(-0.5f);
            case 242:
                return Float.floatToRawIntBits(1.0f);
            case 243:
                return Float.floatToRawIntBits(-1.0f);
            case 244:
                return Float.floatToRawIntBits(2.0f);
            case 245:
                return Float.floatToRawIntBits(-2.0f);
            case 246:
                return Float.floatToRawIntBits(4.0f);
            case 247:
                return Float.floatToRawIntBits(-4.0f);
            case 248:
                return Float.floatToRawIntBits(1.0f / (2.0f * (float) Math.PI));
            default:
                throw new CpuException("unsupported RDNA 4 scalar operand " + code
                        + " at pc 0x" + Long.toHexString(pc));
        }
    }

    private void writeScalar(int code, int value) {
        if (code >= 0 && code < SGPRS) {
            s[code] = value;
            return;
        }
        if (code >= 108 && code < 124) {
            ttmp[code - 108] = value;
            return;
        }
        switch (code) {
            case 106 -> vccLo = value;
            case 107 -> vccHi = value;
            case SGPR_NULL -> {
                // NULL discards writes.
            }
            case SGPR_M0 -> m0 = value;
            case SGPR_EXEC_LO -> execLo = value;
            case SGPR_EXEC_HI -> execHi = value;
            default -> throw new CpuException("unsupported RDNA 4 scalar destination " + code
                    + " at pc 0x" + Long.toHexString(pc));
        }
    }

    private long sgprPair(int index) {
        if ((index & 1) != 0 || index < 0 || index + 1 >= SGPRS) {
            throw new CpuException("invalid RDNA 4 SGPR pair s" + index
                    + " at pc 0x" + Long.toHexString(pc));
        }
        return ulong(s[index]) | (ulong(s[index + 1]) << 32);
    }

    private void writeSgprPair(int index, long value) {
        if ((index & 1) != 0 || index < 0 || index + 1 >= SGPRS) {
            throw new CpuException("invalid RDNA 4 SGPR pair s" + index
                    + " at pc 0x" + Long.toHexString(pc));
        }
        s[index] = (int) value;
        s[index + 1] = (int) (value >>> 32);
    }

    private int vectorSource(int code, int lane, int literal) {
        if (code >= 256 && code <= 511) {
            return v[code - 256][lane];
        }
        if (code == 233 || code == 234 || code == 250) {
            throw new CpuException("RDNA 4 DPP operands are not implemented at pc 0x"
                    + Long.toHexString(pc));
        }
        return scalar(code, literal);
    }

    private int vgprSource(int reg, int lane) {
        return v[reg & 0xFF][lane];
    }

    private int laneMask(int lane) {
        return 1 << lane;
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        long at = pc;
        int w0 = (int) memory.read32(at);
        int top9 = w0 >>> 23;
        int top6 = w0 >>> 26;
        if (top9 == 0x17D) {
            stepSop1(w0, at);
        } else if (top9 == 0x17E) {
            stepSopc(w0, at);
        } else if (top9 == 0x17F) {
            stepSopp(w0, at);
        } else if ((w0 >>> 28) == 0xB) {
            stepSopk(w0, at);
        } else if ((w0 >>> 30) == 2) {
            stepSop2(w0, at);
        } else if (top6 == 53) {
            stepVop3(w0, (int) memory.read32(at + 4), at);
        } else if (top6 == 54) {
            stepVds(w0, (int) memory.read32(at + 4), at);
        } else if (top6 == 61) {
            stepSmem(w0, (int) memory.read32(at + 4), at);
        } else if ((w0 >>> 25) == 0x3F) {
            stepVop1(w0, at);
        } else if ((w0 >>> 25) == 0x3E) {
            stepVopc(w0, at);
        } else if ((w0 >>> 31) == 0) {
            stepVop2(w0, at);
        } else {
            throw unsupported(w0, at);
        }
    }

    private void stepSop1(int w0, long at) {
        int op = (w0 >>> 8) & 0xFF;
        int sdst = (w0 >>> 16) & 0x7F;
        int ssrc = w0 & 0xFF;
        int literal = 0;
        long next = at + 4;
        if (ssrc == 254) {
            throw unsupported(w0, at);
        }
        if (ssrc == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        switch (op) {
            case 0 -> { // S_MOV_B32
                writeScalar(sdst, scalar(ssrc, literal));
                pc = next;
            }
            case 2 -> { // S_CMOV_B32
                if (scc != 0) {
                    writeScalar(sdst, scalar(ssrc, literal));
                }
                pc = next;
            }
            case 4 -> { // S_BREV_B32
                writeScalar(sdst, bitReverse(scalar(ssrc, literal)));
                pc = next;
            }
            case 8 -> { // S_CTZ_I32_B32
                writeScalar(sdst, countTrailingZeros(scalar(ssrc, literal)));
                pc = next;
            }
            case 10 -> { // S_CLZ_I32_U32
                writeScalar(sdst, countLeadingZeros(scalar(ssrc, literal)));
                pc = next;
            }
            case 12 -> { // S_CLS_I32
                writeScalar(sdst, leadingSignBits(scalar(ssrc, literal)));
                pc = next;
            }
            case 14 -> { // S_SEXT_I32_I8
                writeScalar(sdst, (byte) scalar(ssrc, literal));
                pc = next;
            }
            case 15 -> { // S_SEXT_I32_I16
                writeScalar(sdst, (short) scalar(ssrc, literal));
                pc = next;
            }
            case 16 -> { // S_BITSET0_B32
                int bit = scalar(ssrc, literal) & 31;
                writeScalar(sdst, scalar(sdst, 0) & ~(1 << bit));
                pc = next;
            }
            case 18 -> { // S_BITSET1_B32
                int bit = scalar(ssrc, literal) & 31;
                writeScalar(sdst, scalar(sdst, 0) | (1 << bit));
                pc = next;
            }
            case 21 -> { // S_ABS_I32
                int result = Math.abs(scalar(ssrc, literal));
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
                pc = next;
            }
            case 22 -> { // S_BCNT0_I32_B32
                int result = 32 - Integer.bitCount(scalar(ssrc, literal));
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
                pc = next;
            }
            case 24 -> { // S_BCNT1_I32_B32
                int result = Integer.bitCount(scalar(ssrc, literal));
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
                pc = next;
            }
            case 30 -> { // S_NOT_B32
                int result = ~scalar(ssrc, literal);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
                pc = next;
            }
            case 32, 34, 36, 38, 40, 42, 44, 46, 48, 50 -> { // *_SAVEEXEC_B32
                stepSaveExec(op, sdst, scalar(ssrc, literal));
                pc = next;
            }
            case 52, 54 -> { // S_AND_NOT0_WREXEC_B32, S_AND_NOT1_WREXEC_B32
                int input = scalar(ssrc, literal);
                int result = op == 52 ? (~input & execLo) : (input & ~execLo);
                execLo = result;
                writeScalar(sdst, result);
                scc = result != 0 ? 1 : 0;
                pc = next;
            }
            case 71 -> { // S_GETPC_B64
                writeSgprPair(sdst, next);
                pc = next;
            }
            case 72 -> { // S_SETPC_B64
                pc = sgprPair(ssrc);
            }
            case 73 -> { // S_SWAPPC_B64
                long target = sgprPair(ssrc);
                writeSgprPair(sdst, next);
                pc = target;
            }
            default -> throw unsupported(w0, at);
        }
    }

    private void stepSaveExec(int op, int sdst, int input) {
        int oldExec = execLo;
        int nextExec = switch (op) {
            case 32 -> input & oldExec;
            case 34 -> input | oldExec;
            case 36 -> input ^ oldExec;
            case 38 -> ~(input & oldExec);
            case 40 -> ~(input | oldExec);
            case 42 -> ~(input ^ oldExec);
            case 44 -> ~input & oldExec;
            case 46 -> ~input | oldExec;
            case 48 -> input & ~oldExec;
            case 50 -> input | ~oldExec;
            default -> throw new CpuException("unsupported RDNA 4 saveexec opcode " + op);
        };
        execLo = nextExec;
        writeScalar(sdst, oldExec);
        scc = nextExec != 0 ? 1 : 0;
    }

    private void stepSop2(int w0, long at) {
        int ssrc0 = w0 & 0xFF;
        int ssrc1 = (w0 >>> 8) & 0xFF;
        int sdst = (w0 >>> 16) & 0x7F;
        int op = (w0 >>> 23) & 0x7F;
        int literal = 0;
        long next = at + 4;
        if (ssrc0 == 254 || ssrc1 == 254) {
            throw unsupported(w0, at);
        }
        if (ssrc0 == 255 || ssrc1 == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        int a = scalar(ssrc0, literal);
        int b = scalar(ssrc1, literal);
        switch (op) {
            case 0 -> { // S_ADD_CO_U32
                long tmp = ulong(a) + ulong(b);
                scc = tmp > 0xFFFF_FFFFL ? 1 : 0;
                writeScalar(sdst, (int) tmp);
            }
            case 1 -> { // S_SUB_CO_U32
                scc = ulong(b) > ulong(a) ? 1 : 0;
                writeScalar(sdst, a - b);
            }
            case 2 -> { // S_ADD_CO_I32
                int result = a + b;
                scc = ((a ^ result) & (b ^ result)) < 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 3 -> { // S_SUB_CO_I32
                int result = a - b;
                scc = ((a ^ b) & (a ^ result)) < 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 4 -> { // S_ADD_CO_CI_U32
                long tmp = ulong(a) + ulong(b) + scc;
                scc = tmp > 0xFFFF_FFFFL ? 1 : 0;
                writeScalar(sdst, (int) tmp);
            }
            case 5 -> { // S_SUB_CO_CI_U32
                int carryIn = scc;
                scc = ulong(b) + carryIn > ulong(a) ? 1 : 0;
                writeScalar(sdst, a - b - carryIn);
            }
            case 6 -> { // S_ABSDIFF_I32
                int result = a - b;
                if (result < 0) {
                    result = -result;
                }
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 8 -> { // S_LSHL_B32
                int result = a << (b & 31);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 10 -> { // S_LSHR_B32
                int result = a >>> (b & 31);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 12 -> { // S_ASHR_I32
                int result = a >> (b & 31);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 14, 15, 16, 17 -> { // S_LSHL1..4_ADD_U32
                int shift = op - 13;
                long tmp = (ulong(a) << shift) + ulong(b);
                scc = tmp > 0xFFFF_FFFFL ? 1 : 0;
                writeScalar(sdst, (int) tmp);
            }
            case 18 -> { // S_MIN_I32
                scc = a < b ? 1 : 0;
                writeScalar(sdst, scc != 0 ? a : b);
            }
            case 19 -> { // S_MIN_U32
                scc = Integer.compareUnsigned(a, b) < 0 ? 1 : 0;
                writeScalar(sdst, scc != 0 ? a : b);
            }
            case 20 -> { // S_MAX_I32
                scc = a >= b ? 1 : 0;
                writeScalar(sdst, scc != 0 ? a : b);
            }
            case 21 -> { // S_MAX_U32
                scc = Integer.compareUnsigned(a, b) >= 0 ? 1 : 0;
                writeScalar(sdst, scc != 0 ? a : b);
            }
            case 22, 24, 26, 28, 30, 32, 34, 36 -> { // bitwise logical
                int result = switch (op) {
                    case 22 -> a & b;
                    case 24 -> a | b;
                    case 26 -> a ^ b;
                    case 28 -> ~(a & b);
                    case 30 -> ~(a | b);
                    case 32 -> ~(a ^ b);
                    case 34 -> a & ~b;
                    default -> a | ~b;
                };
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 38 -> { // S_BFE_U32
                int result = bitfieldExtractUnsigned(a, b & 31, (b >>> 16) & 0x7F);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 39 -> { // S_BFE_I32
                int result = bitfieldExtractSigned(a, b & 31, (b >>> 16) & 0x7F);
                scc = result != 0 ? 1 : 0;
                writeScalar(sdst, result);
            }
            case 42 -> { // S_BFM_B32
                writeScalar(sdst, bitfieldMask(a, b));
            }
            case 44 -> { // S_MUL_I32
                writeScalar(sdst, a * b);
            }
            case 45 -> { // S_MUL_HI_U32
                writeScalar(sdst, (int) (unsignedMultiplyHigh(a, b)));
            }
            case 46 -> { // S_MUL_HI_I32
                writeScalar(sdst, (int) (((long) a * (long) b) >>> 32));
            }
            case 48 -> { // S_CSELECT_B32
                writeScalar(sdst, scc != 0 ? a : b);
            }
            case 50 -> { // S_PACK_LL_B32_B16
                writeScalar(sdst, (b & 0xFFFF) << 16 | (a & 0xFFFF));
            }
            case 51 -> { // S_PACK_LH_B32_B16
                writeScalar(sdst, (b & 0xFFFF_0000) | (a & 0xFFFF));
            }
            case 52 -> { // S_PACK_HH_B32_B16
                writeScalar(sdst, (b & 0xFFFF_0000) | ((a >>> 16) & 0xFFFF));
            }
            case 53 -> { // S_PACK_HL_B32_B16
                writeScalar(sdst, (b & 0xFFFF) << 16 | ((a >>> 16) & 0xFFFF));
            }
            default -> throw unsupported(w0, at);
        }
        pc = next;
    }

    private static long unsignedMultiplyHigh(int a, int b) {
        long ua = ulong(a);
        long ub = ulong(b);
        long high = Math.multiplyHigh(ua, ub);
        if (ua < 0) {
            high += ub;
        }
        if (ub < 0) {
            high += ua;
        }
        return high;
    }

    private void stepSopk(int w0, long at) {
        int op = (w0 >>> 23) & 0x1F;
        int sdst = (w0 >>> 16) & 0x7F;
        int simm = sx(w0 & 0xFFFF, 16);
        long next = at + 4;
        switch (op) {
            case 0 -> { // S_MOVK_I32
                writeScalar(sdst, simm);
                pc = next;
            }
            case 2 -> { // S_CMOVK_I32
                if (scc != 0) {
                    writeScalar(sdst, simm);
                }
                pc = next;
            }
            case 15 -> { // S_ADDK_CO_I32
                int a = scalar(sdst, 0);
                int result = a + simm;
                scc = ((a ^ result) & (simm ^ result)) < 0 ? 1 : 0;
                writeScalar(sdst, result);
                pc = next;
            }
            case 16 -> { // S_MULK_I32
                writeScalar(sdst, scalar(sdst, 0) * simm);
                pc = next;
            }
            case 20 -> { // S_CALL_B64
                writeSgprPair(sdst, next);
                pc = next + (long) simm * 4L;
            }
            default -> throw unsupported(w0, at);
        }
    }

    private void stepSopc(int w0, long at) {
        int ssrc0 = w0 & 0xFF;
        int ssrc1 = (w0 >>> 8) & 0xFF;
        int op = (w0 >>> 16) & 0x7F;
        int literal = 0;
        long next = at + 4;
        if (ssrc0 == 254 || ssrc1 == 254) {
            throw unsupported(w0, at);
        }
        if (ssrc0 == 255 || ssrc1 == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        int a = scalar(ssrc0, literal);
        int b = scalar(ssrc1, literal);
        boolean result = switch (op) {
            case 0, 6 -> a == b;
            case 1, 7 -> a != b;
            case 2 -> a > b;
            case 3 -> a >= b;
            case 4 -> a < b;
            case 5 -> a <= b;
            case 8 -> Integer.compareUnsigned(a, b) > 0;
            case 9 -> Integer.compareUnsigned(a, b) >= 0;
            case 10 -> Integer.compareUnsigned(a, b) < 0;
            case 11 -> Integer.compareUnsigned(a, b) <= 0;
            case 12 -> ((a >>> (b & 31)) & 1) == 0;
            case 13 -> ((a >>> (b & 31)) & 1) != 0;
            default -> throw unsupported(w0, at);
        };
        scc = result ? 1 : 0;
        pc = next;
    }

    private void stepSopp(int w0, long at) {
        int op = (w0 >>> 16) & 0x7F;
        int simm = sx(w0 & 0xFFFF, 16);
        long next = at + 4;
        long target = next + (long) simm * 4L;
        switch (op) {
            case 0, 8, 10, 11, 60, 64, 65, 66, 67, 68, 70, 71, 72, 73 -> pc = next;
            case 32 -> pc = target; // S_BRANCH
            case 33 -> pc = scc == 0 ? target : next; // S_CBRANCH_SCC0
            case 34 -> pc = scc != 0 ? target : next; // S_CBRANCH_SCC1
            case 35 -> pc = vccLo == 0 ? target : next; // S_CBRANCH_VCCZ
            case 36 -> pc = vccLo != 0 ? target : next; // S_CBRANCH_VCCNZ
            case 37 -> pc = execLo == 0 ? target : next; // S_CBRANCH_EXECZ
            case 38 -> pc = execLo != 0 ? target : next; // S_CBRANCH_EXECNZ
            case 48, 49 -> { // S_ENDPGM, S_ENDPGM_SAVED
                syscalls.dispatch(arch(), 93, ulong(s[0]));
                pc = next;
            }
            case SOPP_SYSCALL -> { // Project extension: S_SYSCALL
                long result = syscalls.dispatch(arch(), ulong(s[0]), ulong(s[1]), ulong(s[2]),
                        ulong(s[3]), ulong(s[4]), ulong(s[5]), ulong(s[6]));
                s[0] = (int) result;
                pc = next;
            }
            default -> throw unsupported(w0, at);
        }
    }

    private void stepVop1(int w0, long at) {
        int op = (w0 >>> 9) & 0x7F;
        int vdst = (w0 >>> 17) & 0xFF;
        int src0 = w0 & 0x1FF;
        if (src0 == 233 || src0 == 234 || src0 == 250 || src0 == 254) {
            throw unsupported(w0, at);
        }
        int literal = 0;
        long next = at + 4;
        if (src0 == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        executeVop1(w0, at, op, vdst, src0, literal);
        pc = next;
    }

    private void executeVop1(int insn, long at, int op, int vdst, int src0, int literal) {
        switch (op) {
            case 0 -> {
                // V_NOP
            }
            case 1, 55, 56, 57, 58, 59, 106, 107 -> {
                for (int lane = 0; lane < LANES; lane++) {
                    if ((execLo & laneMask(lane)) == 0) {
                        continue;
                    }
                    int value = vectorSource(src0, lane, literal);
                    int result = switch (op) {
                        case 1 -> value; // V_MOV_B32
                        case 55 -> ~value; // V_NOT_B32
                        case 56 -> bitReverse(value); // V_BFREV_B32
                        case 57 -> countLeadingZeros(value); // V_CLZ_I32_U32
                        case 58 -> countTrailingZeros(value); // V_CTZ_I32_B32
                        case 59 -> leadingSignBits(value); // V_CLS_I32
                        case 106 -> (short) value; // V_CVT_I32_I16
                        default -> value & 0xFFFF; // V_CVT_U32_U16
                    };
                    v[vdst][lane] = result;
                }
            }
            default -> throw unsupported(insn, at);
        }
    }

    private void stepVop2(int w0, long at) {
        int op = (w0 >>> 25) & 0x3F;
        int vdst = (w0 >>> 17) & 0xFF;
        int vsrc1 = (w0 >>> 9) & 0xFF;
        int src0 = w0 & 0x1FF;
        if (src0 == 233 || src0 == 234 || src0 == 250 || src0 == 254) {
            throw unsupported(w0, at);
        }
        int literal = 0;
        long next = at + 4;
        if (src0 == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        executeVop2(w0, at, op, vdst, src0, vsrc1, literal);
        pc = next;
    }

    private void executeVop2(int insn, long at, int op, int vdst, int src0, int vsrc1, int literal) {
        if (!isSupportedVop2(op)) {
            throw unsupported(insn, at);
        }
        for (int lane = 0; lane < LANES; lane++) {
            if ((execLo & laneMask(lane)) == 0) {
                continue;
            }
            int a = vectorSource(src0, lane, literal);
            int b = vgprSource(vsrc1, lane);
            int carryIn = (vccLo >>> lane) & 1;
            int carryOut = -1;
            int result;
            switch (op) {
                case 1 -> result = carryIn != 0 ? b : a; // V_CNDMASK_B32
                case 9 -> result = sext24(a) * sext24(b); // V_MUL_I32_I24
                case 10 -> result = (int) (((long) sext24(a) * (long) sext24(b)) >>> 32);
                case 11 -> result = (int) (ulong(a) * (ulong(b) & 0x00FF_FFFFL));
                case 12 -> result = (int) ((ulong(a) * (ulong(b) & 0x00FF_FFFFL)) >>> 32);
                case 17 -> result = a < b ? a : b;
                case 18 -> result = a > b ? a : b;
                case 19 -> result = Integer.compareUnsigned(a, b) < 0 ? a : b;
                case 20 -> result = Integer.compareUnsigned(a, b) > 0 ? a : b;
                case 24 -> result = b << (a & 31); // V_LSHLREV_B32
                case 25 -> result = b >>> (a & 31); // V_LSHRREV_B32
                case 26 -> result = b >> (a & 31); // V_ASHRREV_I32
                case 27 -> result = a & b;
                case 28 -> result = a | b;
                case 29 -> result = a ^ b;
                case 30 -> result = ~(a ^ b);
                case 32 -> { // V_ADD_CO_CI_U32
                    long tmp = ulong(a) + ulong(b) + carryIn;
                    result = (int) tmp;
                    carryOut = tmp > 0xFFFF_FFFFL ? 1 : 0;
                }
                case 33 -> { // V_SUB_CO_CI_U32
                    result = a - b - carryIn;
                    carryOut = ulong(b) + carryIn > ulong(a) ? 1 : 0;
                }
                case 34 -> { // V_SUBREV_CO_CI_U32
                    result = b - a - carryIn;
                    carryOut = ulong(a) + carryIn > ulong(b) ? 1 : 0;
                }
                case 37 -> result = a + b; // V_ADD_NC_U32
                case 38 -> result = a - b; // V_SUB_NC_U32
                case 39 -> result = b - a; // V_SUBREV_NC_U32
                default -> throw unsupported(insn, at);
            }
            v[vdst][lane] = result;
            if (carryOut >= 0) {
                if (carryOut != 0) {
                    vccLo |= laneMask(lane);
                } else {
                    vccLo &= ~laneMask(lane);
                }
            }
        }
        if (op >= 32 && op <= 34) {
            vccHi = 0;
        }
    }

    private static boolean isSupportedVop2(int op) {
        return switch (op) {
            case 1, 9, 10, 11, 12, 17, 18, 19, 20, 24, 25, 26, 27, 28, 29, 30,
                    32, 33, 34, 37, 38, 39 -> true;
            default -> false;
        };
    }

    private void stepVopc(int w0, long at) {
        int op = (w0 >>> 17) & 0xFF;
        int vsrc1 = (w0 >>> 9) & 0xFF;
        int src0 = w0 & 0x1FF;
        if (src0 == 233 || src0 == 234 || src0 == 250 || src0 == 254) {
            throw unsupported(w0, at);
        }
        int literal = 0;
        long next = at + 4;
        if (src0 == 255) {
            literal = (int) memory.read32(at + 4);
            next = at + 8;
        }
        int mask = compareMask(w0, at, op, src0, vsrc1, literal);
        if (op >= 128) {
            execLo = mask;
            execHi = 0;
        } else {
            vccLo = mask;
            vccHi = 0;
        }
        pc = next;
    }

    private int compareMask(int insn, long at, int op, int src0, int vsrc1, int literal) {
        boolean cmpX = op >= 128;
        int base = cmpX ? op - 128 : op;
        if (!isSupportedCompare(base)) {
            throw unsupported(insn, at);
        }
        int mask = 0;
        for (int lane = 0; lane < LANES; lane++) {
            if ((execLo & laneMask(lane)) == 0) {
                continue;
            }
            int a = vectorSource(src0, lane, literal);
            int b = vgprSource(vsrc1, lane);
            if (compareInteger(base, a, b)) {
                mask |= laneMask(lane);
            }
        }
        return mask;
    }

    private static boolean isSupportedCompare(int base) {
        return (base >= 49 && base <= 54)
                || (base >= 57 && base <= 62)
                || (base >= 65 && base <= 70)
                || (base >= 73 && base <= 78);
    }

    private static boolean compareInteger(int base, int a, int b) {
        if (base >= 49 && base <= 62) {
            boolean signed = base <= 54;
            int left = signed ? (short) a : a & 0xFFFF;
            int right = signed ? (short) b : b & 0xFFFF;
            int rel = base <= 54 ? base - 49 : base - 57;
            return switch (rel) {
                case 0 -> left < right;
                case 1 -> left == right;
                case 2 -> left <= right;
                case 3 -> left > right;
                case 4 -> left != right;
                default -> left >= right;
            };
        }
        boolean signed = base <= 70;
        int rel = signed ? base - 65 : base - 73;
        return switch (rel) {
            case 0 -> signed ? a < b : Integer.compareUnsigned(a, b) < 0;
            case 1 -> a == b;
            case 2 -> signed ? a <= b : Integer.compareUnsigned(a, b) <= 0;
            case 3 -> signed ? a > b : Integer.compareUnsigned(a, b) > 0;
            case 4 -> a != b;
            default -> signed ? a >= b : Integer.compareUnsigned(a, b) >= 0;
        };
    }

    private void stepVop3(int w0, int w1, long at) {
        int vdst = w0 & 0xFF;
        int op = (w0 >>> 16) & 0x3FF;
        int src0 = w1 & 0x1FF;
        int src1 = (w1 >>> 9) & 0x1FF;
        int src2 = (w1 >>> 18) & 0x1FF;
        if ((w0 & 0x0000_FF00) != 0 || (w1 & 0xF800_0000) != 0) {
            throw unsupported(w0, at);
        }
        if (src0 == 254 || src1 == 254 || src2 == 254
                || src0 == 233 || src0 == 234 || src0 == 250
                || src1 == 233 || src1 == 234 || src1 == 250
                || src2 == 233 || src2 == 234 || src2 == 250) {
            throw unsupported(w0, at);
        }
        int literal = 0;
        long next = at + 8;
        if (src0 == 255 || src1 == 255 || src2 == 255) {
            literal = (int) memory.read32(at + 8);
            next = at + 12;
        }
        if (isSupportedCompare(op) || isSupportedCompare(op - 128)) {
            boolean cmpX = op >= 128;
            int base = cmpX ? op - 128 : op;
            if (!isSupportedCompare(base)) {
                throw unsupported(w0, at);
            }
            int mask = 0;
            for (int lane = 0; lane < LANES; lane++) {
                if ((execLo & laneMask(lane)) == 0) {
                    continue;
                }
                int a = vectorSource(src0, lane, literal);
                int b = vectorSource(src1, lane, literal);
                if (compareInteger(base, a, b)) {
                    mask |= laneMask(lane);
                }
            }
            if (cmpX) {
                execLo = mask;
                execHi = 0;
            } else {
                writeScalar(vdst, mask);
            }
            pc = next;
            return;
        }
        if (op >= 256 && op < 384) {
            int op2 = op - 256;
            if (op2 == 1 || op2 == 32 || op2 == 33 || op2 == 34 || !isSupportedVop2(op2)) {
                throw unsupported(w0, at);
            }
            executeVop3Two(w0, at, op2, vdst, src0, src1, literal);
            pc = next;
            return;
        }
        if (op >= 384 && op <= 511) {
            executeVop1(w0, at, op - 384, vdst, src0, literal);
            pc = next;
            return;
        }
        if (op == 812 || op == 813 || op == 814) { // V_MUL_LO_U32, V_MUL_HI_U32, V_MUL_HI_I32
            executeVop3Two(w0, at, op, vdst, src0, src1, literal);
            pc = next;
            return;
        }
        if (op == 797) { // V_BFM_B32
            executeVop3Two(w0, at, op, vdst, src0, src1, literal);
            pc = next;
            return;
        }
        if (op == 798) { // V_BCNT_U32_B32
            executeVop3Two(w0, at, op, vdst, src0, src1, literal);
            pc = next;
            return;
        }
        if (isSupportedVop3Three(op)) {
            executeVop3Three(w0, at, op, vdst, src0, src1, src2, literal);
            pc = next;
            return;
        }
        throw unsupported(w0, at);
    }

    private void executeVop3Two(int insn, long at, int op, int vdst, int src0, int src1,
                                int literal) {
        for (int lane = 0; lane < LANES; lane++) {
            if ((execLo & laneMask(lane)) == 0) {
                continue;
            }
            int a = vectorSource(src0, lane, literal);
            int b = vectorSource(src1, lane, literal);
            int result;
            switch (op) {
                case 9, 265, 267 -> result = op == 9 || op == 265
                        ? sext24(a) * sext24(b)
                        : (int) (ulong(a) * (ulong(b) & 0x00FF_FFFFL));
                case 10, 266, 268 -> result = op == 10 || op == 266
                        ? (int) (((long) sext24(a) * (long) sext24(b)) >>> 32)
                        : (int) ((ulong(a) * (ulong(b) & 0x00FF_FFFFL)) >>> 32);
                case 11 -> result = (int) (ulong(a) * (ulong(b) & 0x00FF_FFFFL));
                case 12 -> result = (int) ((ulong(a) * (ulong(b) & 0x00FF_FFFFL)) >>> 32);
                case 17, 273 -> result = a < b ? a : b;
                case 18, 274 -> result = a > b ? a : b;
                case 19, 275 -> result = Integer.compareUnsigned(a, b) < 0 ? a : b;
                case 20, 276 -> result = Integer.compareUnsigned(a, b) > 0 ? a : b;
                case 24, 280 -> result = b << (a & 31);
                case 25, 281 -> result = b >>> (a & 31);
                case 26, 282 -> result = b >> (a & 31);
                case 27, 283 -> result = a & b;
                case 28, 284 -> result = a | b;
                case 29, 285 -> result = a ^ b;
                case 30, 286 -> result = ~(a ^ b);
                case 37, 293 -> result = a + b;
                case 38, 294 -> result = a - b;
                case 39, 295 -> result = b - a;
                case 797 -> result = bitfieldMask(a, b);
                case 798 -> result = b + Integer.bitCount(a);
                case 812 -> result = a * b;
                case 813 -> result = (int) unsignedMultiplyHigh(a, b);
                case 814 -> result = (int) (((long) a * (long) b) >>> 32);
                default -> throw unsupported(insn, at);
            }
            v[vdst][lane] = result;
        }
    }

    private static boolean isSupportedVop3Three(int op) {
        return switch (op) {
            case 522, 523, 528, 529, 538, 539, 541, 542, 576,
                    581, 582, 583, 597, 598, 599, 600 -> true;
            default -> false;
        };
    }

    private void executeVop3Three(int insn, long at, int op, int vdst, int src0, int src1,
                                  int src2, int literal) {
        for (int lane = 0; lane < LANES; lane++) {
            if ((execLo & laneMask(lane)) == 0) {
                continue;
            }
            int a = vectorSource(src0, lane, literal);
            int b = vectorSource(src1, lane, literal);
            int c = vectorSource(src2, lane, literal);
            int result = switch (op) {
                case 522 -> sext24(a) * sext24(b) + c;
                case 523 -> (int) (ulong(a) * (ulong(b) & 0x00FF_FFFFL) + ulong(c));
                case 528 -> bitfieldExtractUnsigned(a, b & 31, c & 31);
                case 529 -> bitfieldExtractSigned(a, b & 31, c & 31);
                case 538 -> Math.min(a, Math.min(b, c));
                case 539 -> {
                    int ab = Integer.compareUnsigned(a, b) < 0 ? a : b;
                    yield Integer.compareUnsigned(ab, c) < 0 ? ab : c;
                }
                case 541 -> Math.max(a, Math.max(b, c));
                case 542 -> {
                    int ab = Integer.compareUnsigned(a, b) > 0 ? a : b;
                    yield Integer.compareUnsigned(ab, c) > 0 ? ab : c;
                }
                case 576 -> a ^ b ^ c;
                case 581 -> (a ^ b) + c;
                case 582 -> (a << (b & 31)) + c;
                case 583 -> (a + b) << (c & 31);
                case 597 -> a + b + c;
                case 598 -> (a << (b & 31)) | c;
                case 599 -> (a & b) | c;
                case 600 -> a | b | c;
                default -> throw unsupported(insn, at);
            };
            v[vdst][lane] = result;
        }
    }

    private void stepSmem(int w0, int w1, long at) {
        int sdata = (w0 >>> 6) & 0x7F;
        int sbase = w0 & 0x3F;
        int op = (w0 >>> 13) & 0x3F;
        int ioffset = w1 & 0x00FF_FFFF;
        if ((ioffset & 0x0080_0000) != 0) {
            ioffset |= 0xFF00_0000;
        }
        int soffset = (w1 >>> 25) & 0x7F;
        long base = sgprPair(sbase << 1);
        long offset = ioffset;
        if (soffset != SGPR_NULL) {
            offset += ulong(scalar(soffset, 0));
        }
        long address = base + offset;
        switch (op) {
            case 0 -> { // S_LOAD_B32
                writeScalar(sdata, (int) memory.read32(address & ~3L));
            }
            case 1 -> { // S_LOAD_B64
                long value = memory.read64(address & ~3L);
                writeScalar(sdata, (int) value);
                writeScalar(sdata + 1, (int) (value >>> 32));
            }
            case 8 -> { // S_LOAD_I8
                writeScalar(sdata, memory.read8(address));
            }
            case 9 -> { // S_LOAD_U8
                writeScalar(sdata, memory.read8(address) & 0xFF);
            }
            case 10 -> { // S_LOAD_I16
                writeScalar(sdata, sx(memory.read16(address & ~1L) & 0xFFFF, 16));
            }
            case 11 -> { // S_LOAD_U16
                writeScalar(sdata, memory.read16(address & ~1L) & 0xFFFF);
            }
            case 33, 36, 37, 38, 39, 40 -> {
                // Cache invalidation and prefetch are no-ops in this model.
            }
            default -> throw unsupported(w0, at);
        }
        pc = at + 8;
    }

    private void stepVds(int w0, int w1, long at) {
        int offset0 = w0 & 0xFF;
        int offset1 = (w0 >>> 8) & 0xFF;
        int op = (w0 >>> 18) & 0xFF;
        int vaddr = w1 & 0xFF;
        int data0 = (w1 >>> 8) & 0xFF;
        int vdst = (w1 >>> 24) & 0xFF;
        int singleOffset = offset0 | (offset1 << 8);
        switch (op) {
            case 13 -> { // DS_STORE_B32
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    memory.write32(address, v[data0][lane]);
                });
            }
            case 30 -> { // DS_STORE_B8
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    memory.write8(address, v[data0][lane]);
                });
            }
            case 31 -> { // DS_STORE_B16
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    memory.write16(address, v[data0][lane]);
                });
            }
            case 54 -> { // DS_LOAD_B32
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = (int) memory.read32(address);
                });
            }
            case 57 -> { // DS_LOAD_I8
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = memory.read8(address);
                });
            }
            case 58 -> { // DS_LOAD_U8
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = memory.read8(address) & 0xFF;
                });
            }
            case 59 -> { // DS_LOAD_I16
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = sx(memory.read16(address) & 0xFFFF, 16);
                });
            }
            case 60 -> { // DS_LOAD_U16
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = memory.read16(address) & 0xFFFF;
                });
            }
            case 77 -> { // DS_STORE_B64
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    memory.write32(address, v[data0][lane]);
                    memory.write32(address + 4, v[(data0 + 1) & 0xFF][lane]);
                });
            }
            case 118 -> { // DS_LOAD_B64
                forEachLane(lane -> {
                    long address = ulong(v[vaddr][lane]) + singleOffset;
                    v[vdst][lane] = (int) memory.read32(address);
                    v[(vdst + 1) & 0xFF][lane] = (int) memory.read32(address + 4);
                });
            }
            case 20 -> {
                // DS_NOP
            }
            default -> throw unsupported(w0, at);
        }
        pc = at + 8;
    }

    private interface LaneAction {
        void run(int lane);
    }

    private void forEachLane(LaneAction action) {
        int active = execLo;
        for (int lane = 0; lane < LANES; lane++) {
            if ((active & laneMask(lane)) != 0) {
                action.run(lane);
            }
        }
    }
}
