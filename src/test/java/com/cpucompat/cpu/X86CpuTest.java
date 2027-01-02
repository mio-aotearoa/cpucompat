/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.x86.X86Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

class X86CpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int[] bytes(int... values) {
        return values;
    }

    @Test
    void movImulAddPushPopAndExitSyscall() {
        int[] program = bytes(
                0x48, 0xC7, 0xC0, 0x05, 0x00, 0x00, 0x00, // mov rax, 5
                0x48, 0xC7, 0xC1, 0x07, 0x00, 0x00, 0x00, // mov rcx, 7
                0x48, 0x0F, 0xAF, 0xC1,                   // imul rax, rcx -> 35
                0x48, 0x01, 0xC8,                         // add rax, rcx -> 42
                0x50,                                     // push rax
                0x5A,                                     // pop rdx
                0x48, 0x89, 0xD7,                         // mov rdi, rdx
                0xB8, 0x3C, 0x00, 0x00, 0x00,             // mov eax, 60
                0x0F, 0x05                                // syscall
        );
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int index = 0; index < program.length; index++) {
            memory.write8(CODE + index, program[index]);
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        X86Cpu cpu = new X86Cpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000L);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted(), "guest must reach the exit system call");
        assertEquals(42, cpu.exitCode());
        assertEquals(42, cpu.register(2)); // rdx
        assertEquals(42, cpu.register(7)); // rdi
        assertEquals(STACK + 0x8000L, cpu.register(4)); // rsp is balanced
    }

    @Test
    void compareAndConditionalBranch() {
        int[] program = bytes(
                0x48, 0xC7, 0xC0, 0x0A, 0x00, 0x00, 0x00, // mov rax, 10
                0x48, 0xC7, 0xC1, 0x03, 0x00, 0x00, 0x00, // mov rcx, 3
                0x48, 0x39, 0xC8,                         // cmp rax, rcx
                0x0F, 0x8E, 0x07, 0x00, 0x00, 0x00,       // jle +7 (not taken)
                0x48, 0xC7, 0xC7, 0x2A, 0x00, 0x00, 0x00, // mov rdi, 42
                0xB8, 0x3C, 0x00, 0x00, 0x00,             // mov eax, 60
                0x0F, 0x05                                // syscall
        );
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.mapRegion(STACK, 0x10000);
        for (int index = 0; index < program.length; index++) {
            memory.write8(CODE + index, program[index]);
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x1000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        X86Cpu cpu = new X86Cpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000L);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        assertEquals(42, cpu.exitCode());
    }
}
