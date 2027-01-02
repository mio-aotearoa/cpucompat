/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.x86.X86_16Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

class X86_16CpuTest {
    private static final int CODE = 0x100;
    private static final int STACK = 0xFFF0;

    @Test
    void arithmeticCompareBranchAndExit() {
        byte[] code = {
            (byte) 0xB8, 0x05, 0x00,       // mov ax, 5
            0x05, 0x07, 0x00,             // add ax, 7 -> 12
            (byte) 0x89, (byte) 0xC1,     // mov cx, ax
            0x3D, 0x0C, 0x00,             // cmp ax, 12
            0x75, 0x08,                   // jne +8 (fail)
            (byte) 0xB8, 0x01, 0x00,       // mov ax, 1 (exit)
            (byte) 0xBB, 0x00, 0x00,       // mov bx, 0
            (byte) 0xCD, (byte) 0x80,      // int 0x80
            (byte) 0xB8, 0x01, 0x00,       // fail: mov ax, 1
            (byte) 0xBB, 0x09, 0x00,       // mov bx, 9
            (byte) 0xCD, (byte) 0x80       // int 0x80
        };
        Memory memory = Memory.create();
        memory.mapRegion(0, 0x10000);
        for (int i = 0; i < code.length; i++) {
            memory.write8(CODE + i, code[i] & 0xFF);
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x100,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        X86_16Cpu cpu = new X86_16Cpu(memory, syscalls);
        cpu.init(CODE, STACK);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        assertEquals(0, cpu.exitCode());
        assertEquals(12, cpu.register(1));
    }
}
