/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.aarch64.AArch64Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

class AArch64CpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int movz(int rd, int imm16) {
        return 0xD280_0000 | (imm16 << 5) | rd;
    }

    private static int addReg(int rd, int rn, int rm) {
        return 0x8B00_0000 | (rm << 16) | (rn << 5) | rd;
    }

    private static int madd(int rd, int rn, int rm, int ra) {
        return 0x9B00_0000 | (rm << 16) | (ra << 10) | (rn << 5) | rd;
    }

    private static int subImm(int rd, int rn, int imm12) {
        return 0xD100_0000 | (imm12 << 10) | (rn << 5) | rd;
    }

    private static int addImm(int rd, int rn, int imm12) {
        return 0x9100_0000 | (imm12 << 10) | (rn << 5) | rd;
    }

    private static int strUnsigned64(int rt, int rn, int byteOffset) {
        return 0xF900_0000 | ((byteOffset >> 3) << 10) | (rn << 5) | rt;
    }

    private static int ldrUnsigned64(int rt, int rn, int byteOffset) {
        return 0xF940_0000 | ((byteOffset >> 3) << 10) | (rn << 5) | rt;
    }

    @Test
    void multiplyStackLoadStoreAndExitSyscall() {
        int[] code = {
                movz(0, 5),
                movz(1, 7),
                addReg(2, 0, 1),             // x2 = 12 (exercises logical? add)
                movz(3, 3),
                madd(4, 2, 3, 31),           // x4 = 12 * 3 = 36 (MUL alias)
                subImm(31, 31, 16),          // sp -= 16
                strUnsigned64(4, 31, 8),     // store x4
                ldrUnsigned64(5, 31, 8),     // load x5
                addImm(0, 5, 1),             // x0 = 37 (exit status)
                movz(8, 93),                 // exit_group
                0xD400_0001                  // svc #0
        };
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int index = 0; index < code.length; index++) {
            memory.write32(CODE + 4L * index, code[index]);
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        AArch64Cpu cpu = new AArch64Cpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000L);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted(), "guest must reach the exit system call");
        assertEquals(37, cpu.exitCode());
        assertEquals(36, cpu.register(4));
        assertEquals(STACK + 0x8000L - 16, cpu.register(31)); // SP
    }
}
