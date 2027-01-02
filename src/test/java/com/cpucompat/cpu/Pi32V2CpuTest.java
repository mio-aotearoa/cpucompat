/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.pi32v2.Pi32V2Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class Pi32V2CpuTest {
    private static final int CODE = 0x100;
    private static final int DATA = 0x300;
    private static final long STACK = 0x8000;

    private static int liU8(int reg, int value) {
        return 0x2040 | ((value & 0x1F) << 8) | (((value >> 5) & 7) << 3) | (reg & 7);
    }

    private static int addRrr(int d, int a, int b) {
        return 0x1C00 | (a << 4) | (((b >> 1) & 3) << 7) | ((b & 1) << 3) | d;
    }

    private static int addRr(int d, int s) {
        return 0x1800 | (s << 4) | d;
    }

    private static int mulRr(int d, int s) {
        return 0x1B00 | (s << 4) | d;
    }

    private static int beqz(int reg, int offsetBytes) {
        int raw = (offsetBytes / 2) & 0xFF;
        return 0x4000 | ((raw & 0x1F) << 8) | (((raw >> 5) & 7) << 4) | reg;
    }

    private static int stW(int base, int data, int offsetWords) {
        int raw = offsetWords & 0x1F;
        return 0x6080 | (raw << 8) | (base << 4) | data;
    }

    private static int ldW(int data, int base, int offsetWords) {
        int raw = offsetWords & 0x1F;
        return 0x6000 | (raw << 8) | (base << 4) | data;
    }

    private static int pushRl(int k) {
        return 0x0460 | k;
    }

    private static int popRl(int k) {
        return 0x0440 | k;
    }

    @Test
    void arithmeticMemoryStackBranchAndExit() {
        List<Integer> halfwords = new ArrayList<>();
        halfwords.add(liU8(0, 5));
        halfwords.add(liU8(1, 7));
        halfwords.add(addRrr(2, 0, 1));       // r2 = 12 (only r0..r7 form)
        halfwords.add(addRr(2, 0));           // r2 += 5 -> 17
        halfwords.add(mulRr(2, 1));           // r2 *= 7 -> 119
        halfwords.add(0xFFC3);                // li.u32 r3, DATA
        halfwords.add(DATA & 0xFFFF);
        halfwords.add((DATA >>> 16) & 0xFFFF);
        halfwords.add(stW(3, 2, 0));
        halfwords.add(ldW(4, 3, 0));
        halfwords.add(beqz(5, 2));            // r5 == 0; skip next instruction
        halfwords.add(liU8(2, 0));            // skipped
        halfwords.add(pushRl(0));             // push r0..r3
        halfwords.add(popRl(0));              // pop r0..r3
        halfwords.add(liU8(0, 1));            // exit
        halfwords.add(liU8(1, 37));
        halfwords.add(0x0021);                // syscall

        Memory memory = Memory.create();
        memory.mapRegion(0, 0x10000);
        long address = CODE;
        for (int word : halfwords) {
            memory.write16(address, word);
            address += 2;
        }
        SyscallHandler syscalls = new SyscallHandler(memory, DATA + 0x100,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        Pi32V2Cpu cpu = new Pi32V2Cpu(memory, syscalls);
        cpu.init(CODE, STACK);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        assertEquals(37, cpu.exitCode());
        assertEquals(119, cpu.register(2));
        assertEquals(119, cpu.register(4));
        assertEquals(STACK, cpu.stackPointer());
    }
}
