/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.riscv.RiscvCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class RiscvCpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int r(int opcode, int rd, int funct3, int rs1, int rs2, int funct7) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int i(int opcode, int rd, int funct3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int s(int funct3, int rs1, int rs2, int imm) {
        return (((imm >> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12)
                | ((imm & 0x1F) << 7) | 0x23;
    }

    private static int b(int funct3, int rs1, int rs2, int imm) {
        return (((imm >> 12) & 1) << 31) | (((imm >> 5) & 0x3F) << 25) | (rs2 << 20)
                | (rs1 << 15) | (funct3 << 12) | (((imm >> 1) & 0xF) << 8)
                | (((imm >> 11) & 1) << 7) | 0x63;
    }

    private static int addi(int rd, int rs1, int imm) {
        return i(0x13, rd, 0, rs1, imm);
    }

    private static int ecall() {
        return 0x0000_0073;
    }

    @Test
    void arithmeticMemoryBranchAndExitSyscall() {
        List<Integer> code = new ArrayList<>();
        code.add(addi(5, 0, 5));                  // x5 = 5
        code.add(addi(6, 0, 7));                  // x6 = 7
        code.add(r(0x33, 7, 0, 5, 6, 0));         // x7 = 12
        code.add(addi(8, 0, 3));                  // x8 = 3
        code.add(r(0x33, 9, 0, 7, 8, 1));         // MUL x9 = 36
        code.add(addi(2, 2, -16));                // sp -= 16
        code.add(s(3, 2, 9, 0));                  // SD x9, 0(sp)
        code.add(i(0x03, 11, 3, 2, 0));           // LD x11, 0(sp)
        code.add(addi(12, 0, -1));                // x12 = -1
        code.add(i(0x13, 13, 5, 12, 0x401));      // SRAI x13, x12, 1 -> -1
        code.add(r(0x33, 14, 0, 9, 13, 0x20));    // SUB x14 = 36 - (-1) = 37
        code.add(addi(15, 0, 37));                // x15 = 37
        int branchIndex = code.size();
        code.add(0);                              // BEQ x14, x15, success
        code.add(addi(10, 0, 99));                // failure path
        code.add(addi(17, 0, 93));
        code.add(ecall());
        int successIndex = code.size();
        code.add(addi(10, 14, 0));                // a0 = x14
        code.add(addi(17, 0, 93));                // a7 = exit
        code.add(ecall());
        code.set(branchIndex, b(0, 14, 15, (successIndex - branchIndex) * 4));

        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int index = 0; index < code.size(); index++) {
            memory.write32(CODE + 4L * index, code.get(index));
        }

        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        RiscvCpu cpu = new RiscvCpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted(), "guest must reach the exit system call");
        assertEquals(37, cpu.exitCode());
        assertEquals(36, cpu.register(9));
        assertEquals(STACK + 0x8000 - 16, cpu.register(2));
    }

    /** Pairs of a compressed instruction and the 32-bit encoding that LLVM gives for it. */
    @Test
    void expandsCompressedInstructions() {
        long[][] pairs = {
            {0x1101, 0xFE010113L}, // c.addi sp, -32
            {0x7139, 0xFC010113L}, // c.addi16sp sp, -64
            {0x0808, 0x01010513L}, // c.addi4spn a0, sp, 16
            {0x6588, 0x0085B503L}, // c.ld a0, 8(a1)
            {0xC1C8, 0x00A5A223L}, // c.sw a0, 4(a1)
            {0x70E2, 0x03813083L}, // c.ldsp ra, 56(sp)
            {0xFC06, 0x02113C23L}, // c.sdsp ra, 56(sp)
            {0x757D, 0xFFFFF537L}, // c.lui a0, 0xfffff
            {0x8D0D, 0x40B50533L}, // c.sub a0, a1
            {0x9D2D, 0x00B5053BL}, // c.addw a0, a1
            {0x8082, 0x00008067L}, // c.jr ra
            {0x0000, 0}, // illegal
        };
        for (long[] pair : pairs) {
            assertEquals(Long.toHexString(pair[1]),
                    Long.toHexString(RiscvCpu.expandCompressed((int) pair[0], 0)),
                    "0x" + Long.toHexString(pair[0]));
        }
    }
}
