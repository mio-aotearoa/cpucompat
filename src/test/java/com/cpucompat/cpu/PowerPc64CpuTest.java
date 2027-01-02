/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.ppc.PowerPc64Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PowerPc64CpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int addi(int rt, int ra, int imm) {
        return (14 << 26) | (rt << 21) | (ra << 16) | (imm & 0xFFFF);
    }

    private static int add(int rt, int ra, int rb) {
        return (31 << 26) | (rt << 21) | (ra << 16) | (rb << 11) | (266 << 1);
    }

    private static int mulld(int rt, int ra, int rb) {
        return (31 << 26) | (rt << 21) | (ra << 16) | (rb << 11) | (233 << 1);
    }

    private static int std(int rs, int ra, int offset) {
        return (62 << 26) | (rs << 21) | (ra << 16) | (offset & 0xFFFC);
    }

    private static int ld(int rt, int ra, int offset) {
        return (58 << 26) | (rt << 21) | (ra << 16) | (offset & 0xFFFC);
    }

    private static int sc() {
        return 17 << 26;
    }

    private static void runBackend(boolean little) {
        List<Integer> words = new ArrayList<>();
        words.add(addi(3, 0, 5));
        words.add(addi(4, 0, 7));
        words.add(add(5, 3, 4));        // r5 = 12
        words.add(mulld(8, 5, 5));      // r8 = 144
        words.add(std(5, 1, -16));      // store 64-bit value
        words.add(ld(7, 1, -16));       // load it back
        words.add(addi(0, 0, 1));       // exit
        words.add(addi(3, 0, 37));
        words.add(sc());

        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int i = 0; i < words.size(); i++) {
            if (little) {
                memory.write32(CODE + 4L * i, words.get(i));
            } else {
                memory.write32BE(CODE + 4L * i, words.get(i));
            }
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        PowerPc64Cpu cpu = new PowerPc64Cpu(memory, syscalls, little);
        cpu.init(CODE, STACK + 0x8000);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted(), "guest must reach the exit system call");
        assertEquals(37, cpu.exitCode());
        assertEquals(12, cpu.register(5));
        assertEquals(144, cpu.register(8));
        assertEquals(12, cpu.register(7));
    }

    @Test
    void bigEndianArithmeticMemoryAndExit() {
        runBackend(false);
    }

    @Test
    void littleEndianArithmeticMemoryAndExit() {
        runBackend(true);
    }
}
