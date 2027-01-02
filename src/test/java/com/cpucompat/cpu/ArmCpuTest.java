/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.arm.ArmCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/** A32 test vectors whose encodings are checked against the ARMv7-A ARM. */
class ArmCpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    @Test
    void arithmeticMultiplyConditionalStackAndExitSyscall() {
        int[] code = {
                0xE3A00005, // mov r0, #5
                0xE3A01007, // mov r1, #7
                0xE0802001, // add r2, r0, r1 -> 12
                0xE0030192, // mul r3, r2, r1 -> 84
                0xE24DD010, // sub sp, sp, #16
                0xE58D3000, // str r3, [sp]
                0xE59D4000, // ldr r4, [sp]
                0xE354002A, // cmp r4, #42
                0xE3A05000, // mov r5, #0
                0x03A05001, // moveq r5, #1 (not taken: r4 > 42)
                0xE0840005, // add r0, r4, r5 -> 84
                0xE3A07001, // mov r7, #1 (ARM exit)
                0xEF000000  // svc #0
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
        ArmCpu cpu = new ArmCpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000L);
        for (int steps = 0; steps < 100 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted(), "guest must reach the exit system call");
        assertEquals(84, cpu.exitCode());
        assertEquals(12, cpu.register(2));
        assertEquals(84, cpu.register(3));
        assertEquals(84, cpu.register(4));
        assertEquals(0, cpu.register(5));
        assertEquals(STACK + 0x8000L - 16, cpu.register(13));
    }
}
