/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.xtensa.XtensaCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class XtensaCpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int movi(int reg, int value) {
        int imm = value & 0xFFF;
        return 2 | (reg << 4) | ((imm >> 8) << 8) | (10 << 12) | ((imm & 0xFF) << 16);
    }

    private static int add(int rd, int rs, int rt) {
        return (8 << 20) | (rd << 12) | (rs << 8) | (rt << 4);
    }

    private static int s32i(int rt, int rs, int offset) {
        return (6 << 12) | (rs << 8) | (offset << 4) | 2;
    }

    private static int l32i(int rt, int rs, int offset) {
        return (2 << 12) | (rs << 8) | (offset << 4) | 2;
    }

    private static int syscall() {
        return 0x5000;
    }

    @Test
    void arithmeticMemoryAndExit() {
        List<Integer> code = new ArrayList<>();
        code.add(movi(2, 5));
        code.add(movi(3, 7));
        code.add(add(4, 2, 3));       // a4 = 12
        code.add(s32i(4, 1, 0));      // store at stack pointer
        code.add(movi(2, 0));
        code.add(l32i(2, 1, 0));      // load 12 into a2
        code.add(movi(2, 93));        // exit syscall number
        code.add(movi(6, 0));
        code.add(syscall());

        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        long address = CODE;
        for (int word : code) {
            memory.write8(address, word);
            memory.write8(address + 1, word >>> 8);
            memory.write8(address + 2, word >>> 16);
            address += 3;
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        XtensaCpu cpu = new XtensaCpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        assertEquals(12, cpu.register(4));
        assertEquals(0, cpu.exitCode());
    }
}
