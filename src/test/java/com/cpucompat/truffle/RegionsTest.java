/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cpucompat.cpu.riscv.RiscvCpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import com.cpucompat.sys.SyscallHandler;
import java.io.InputStream;
import java.io.OutputStream;
import org.junit.jupiter.api.Test;

/** Checks that regions behave exactly like the normal interpreter. */
class RegionsTest {
    private static final long CODE = 0x1000;
    private static final long DATA = 0x2000;
    private static final int LOOP_FOREVER = jump(0);

    private static int addi(int rd, int rs1, int imm) {
        return imm << 20 | rs1 << 15 | rd << 7 | 0x13;
    }

    private static int lui(int rd, int page) {
        return page << 12 | rd << 7 | 0x37;
    }

    private static int lw(int rd, int rs1) {
        return rs1 << 15 | 2 << 12 | rd << 7 | 0x03;
    }

    private static int sw(int rs2, int rs1) {
        return rs2 << 20 | rs1 << 15 | 2 << 12 | 0x23;
    }

    private static int branch(int funct3, int rs1, int rs2, int offset) {
        return (offset >> 12 & 1) << 31 | (offset >> 5 & 0x3F) << 25 | rs2 << 20 | rs1 << 15
                | funct3 << 12 | (offset >> 1 & 0xF) << 8 | (offset >> 11 & 1) << 7 | 0x63;
    }

    private static int beq(int rs1, int rs2, int offset) {
        return branch(0, rs1, rs2, offset);
    }

    private static int bne(int rs1, int rs2, int offset) {
        return branch(1, rs1, rs2, offset);
    }

    private static int jump(int offset) {
        return (offset >> 20 & 1) << 31 | (offset >> 1 & 0x3FF) << 21 | (offset >> 11 & 1) << 20
                | (offset >> 12 & 0xFF) << 12 | 0x6F;
    }

    private static RiscvCpu cpu(boolean regions, int[] data, int... code) {
        Memory memory = Memory.create();
        memory.mapRegion(CODE, Memory.PAGE_SIZE);
        memory.mapRegion(DATA, Memory.PAGE_SIZE);
        for (int i = 0; i < code.length; i++) {
            memory.write32(CODE + 4L * i, code[i]);
        }
        for (int i = 0; i < data.length; i++) {
            memory.write32(DATA + 4L * i, data[i]);
        }
        memory.markExecutable(CODE, Memory.PAGE_SIZE);
        SyscallHandler syscalls = new SyscallHandler(memory, 0x9000, InputStream.nullInputStream(),
                OutputStream.nullOutputStream(), OutputStream.nullOutputStream(), false, 64, false);
        RiscvCpu cpu = new RiscvCpu(memory, syscalls);
        cpu.init(CODE, 0);
        if (regions) {
            cpu.setRegions(new Regions(null, cpu, memory, 2, true));
        }
        return cpu;
    }

    private static void assertSameState(RiscvCpu expected, RiscvCpu actual, String message) {
        assertEquals(expected.pc(), actual.pc(), message);
        for (int i = 0; i < 32; i++) {
            assertEquals(expected.register(i), actual.register(i), message + ", x" + i);
        }
    }

    @Test
    void stepLimitIsExact() {
        int[] code = {
            addi(5, 0, 60),
            addi(6, 6, 3), // loop
            addi(9, 9, 1),
            beq(9, 0, 8),
            addi(8, 8, 1),
            addi(5, 5, -1),
            bne(5, 0, -20),
            LOOP_FOREVER,
        };
        for (int limit = 1; limit < 500; limit++) {
            RiscvCpu expected = cpu(false, new int[0], code);
            RiscvCpu actual = cpu(true, new int[0], code);
            assertEquals(-1, expected.run(limit));
            assertEquals(-1, actual.run(limit));
            assertSameState(expected, actual, "limit " + limit);
        }
    }

    /** Patches an instruction of the running loop when x5 reaches a value, or always. */
    private static void selfModifying(boolean always, long expectedSum) {
        int[] data = {addi(6, 6, 2)};
        int[] code = {
            addi(5, 0, 300),
            addi(15, 0, 100),
            lui(10, 1),
            addi(10, 10, 32), // address of the patched instruction
            lui(14, 2),
            lw(11, 14),
            always ? addi(0, 0, 0) : bne(5, 15, 8), // loop
            sw(11, 10),
            addi(6, 6, 1), // patched
            addi(5, 5, -1),
            bne(5, 0, -16),
            LOOP_FOREVER,
        };
        RiscvCpu expected = cpu(false, data, code);
        RiscvCpu actual = cpu(true, data, code);
        expected.run(5000);
        actual.run(5000);
        assertEquals(expectedSum, expected.register(6));
        assertSameState(expected, actual, "self-modifying");
    }

    @Test
    void regionsNoticeChangedCode() {
        selfModifying(false, 200 + 2 * 100);
        selfModifying(true, 2 * 300);
    }

    @Test
    void faultsKeepTheProgramCounter() {
        int[] code = {
            lui(10, 2),
            sw(0, 10), // loop
            addi(10, 10, 4),
            jump(-8),
        };
        for (boolean regions : new boolean[] {false, true}) {
            RiscvCpu cpu = cpu(regions, new int[0], code);
            MemoryFault fault = assertThrows(MemoryFault.class, () -> cpu.run(0));
            assertEquals(DATA + Memory.PAGE_SIZE, fault.address());
            assertEquals(CODE + 4, cpu.pc());
        }
    }
}
