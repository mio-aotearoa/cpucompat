/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.riscv.Riscv128Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class Riscv128CpuTest {
    private static final int CODE = 0x100;
    private static final long STACK = 0x8000;

    private static int addi(int rd, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (rd << 7) | 0x13;
    }

    private static int r(int opcode, int rd, int funct3, int rs1, int rs2, int funct7) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    @Test
    void wrapsAt128BitsAndExits() {
        List<Integer> code = new ArrayList<>();
        code.add(addi(5, 0, -1));                                  // x5 = -1 in 128 bits
        code.add(addi(6, 0, 1));                                   // x6 = 1
        code.add(r(0x33, 7, 0, 5, 6, 0));                          // x7 = x5 + x6 = 0
        code.add(r(0x33, 8, 0, 5, 5, 0));                          // x8 = x5 + x5 = -2
        code.add((127 << 20) | (6 << 15) | (1 << 12) | (9 << 7) | 0x13);  // slli x9, x6, 127
        code.add(((0x4000_0000) | (127 << 20) | (9 << 15) | (5 << 12) | (12 << 7) | 0x13)); // srai x12, x9, 127
        code.add((0x300 << 20) | (6 << 15) | (1 << 12) | 0x73);    // csrrw x0, 0x300, x6
        code.add((0x300 << 20) | (2 << 12) | (11 << 7) | 0x73);    // csrrs x11, 0x300, x0
        code.add(addi(10, 0, 42));
        code.add(addi(17, 0, 93));
        code.add(0x0000_0073);                                     // ecall

        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int i = 0; i < code.size(); i++) {
            memory.write32(CODE + 4L * i, code.get(i));
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        Riscv128Cpu cpu = new Riscv128Cpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        assertEquals(42, cpu.exitCode());
        assertEquals(BigInteger.ZERO, cpu.register128(7));
        assertEquals(BigInteger.ONE.shiftLeft(128).subtract(BigInteger.TWO), cpu.register128(8));
        assertEquals(BigInteger.ONE.shiftLeft(127), cpu.register128(9));
        assertEquals(BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE), cpu.register128(12));
        assertEquals(BigInteger.ONE, cpu.register128(11));
        assertEquals(-1L, cpu.register(5));
        assertEquals(-2L, cpu.register(8));
    }
}
