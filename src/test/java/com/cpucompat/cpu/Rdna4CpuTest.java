/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.cpu.rdna4.Rdna4Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class Rdna4CpuTest {
    private static final int CODE = 0x1000;
    private static final long STACK = 0x8000_0000L;

    private static int sop1(int op, int sdst, int ssrc) {
        return 0xBE80_0000 | (op << 8) | (sdst << 16) | ssrc;
    }

    private static int sop2(int op, int sdst, int ssrc0, int ssrc1) {
        return 0x8000_0000 | (op << 23) | (sdst << 16) | (ssrc1 << 8) | ssrc0;
    }

    private static int sopk(int op, int sdst, int simm) {
        return 0xB000_0000 | (op << 23) | (sdst << 16) | (simm & 0xFFFF);
    }

    private static int sopp(int op, int simm) {
        return 0xBF80_0000 | (op << 16) | (simm & 0xFFFF);
    }

    private static int vop1(int op, int vdst, int src0) {
        return 0x7E00_0000 | (op << 9) | (vdst << 17) | src0;
    }

    private static int vop2(int op, int vdst, int src0, int vsrc1) {
        return (op << 25) | (vdst << 17) | (vsrc1 << 9) | src0;
    }

    private static int vopc(int op, int src0, int vsrc1) {
        return 0x7C00_0000 | (op << 17) | (vsrc1 << 9) | src0;
    }

    private static int[] vop3(int op, int vdst, int src0, int src1, int src2) {
        int w0 = 0xD400_0000 | (op << 16) | vdst;
        int w1 = src0 | (src1 << 9) | (src2 << 18);
        return new int[] {w0, w1};
    }

    private static int[] vds(int op, int addr, int data0, int vdst) {
        int w0 = 0xD800_0000 | (op << 18);
        int w1 = (vdst << 24) | (data0 << 8) | addr;
        return new int[] {w0, w1};
    }

    private static int[] smem(int op, int sdata, int sbase, int ioffset, int soffset) {
        int w0 = 0xF400_0000 | (op << 13) | (sdata << 6) | sbase;
        int w1 = (soffset << 25) | (ioffset & 0x00FF_FFFF);
        return new int[] {w0, w1};
    }

    private static List<Integer> words(int... values) {
        List<Integer> result = new ArrayList<>();
        for (int value : values) {
            result.add(value);
        }
        return result;
    }

    private static void addAll(List<Integer> code, int[] pair) {
        code.add(pair[0]);
        code.add(pair[1]);
    }

    private static Rdna4Cpu run(List<Integer> code) {
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x10000);
        memory.mapRegion(STACK, 0x10000);
        long address = CODE;
        for (int word : code) {
            memory.write32(address, word);
            address += 4;
        }
        SyscallHandler syscalls = new SyscallHandler(memory, CODE + 0x10000,
                InputStream.nullInputStream(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), false);
        Rdna4Cpu cpu = new Rdna4Cpu(memory, syscalls);
        cpu.init(CODE, STACK + 0x8000);
        for (int steps = 0; steps < 200 && !cpu.halted(); steps++) {
            cpu.step();
        }
        assertTrue(cpu.halted());
        return cpu;
    }

    @Test
    void scalarVectorAndMemoryPath() {
        List<Integer> code = words(
                sopk(0, 0, 5),                  // s0 = 5
                sopk(0, 1, 7),                  // s1 = 7
                sop2(0, 2, 0, 1),               // s2 = s0 + s1 = 12
                sop2(44, 3, 2, 1),              // s3 = s2 * s1 = 84
                sopk(0, 5, 0x2000),             // s5 = store address
                sopk(0, 10, 0x2000),            // s10:s11 = 0x2000
                sopk(0, 11, 0),
                vop1(1, 4, 5),                  // v4 = s5 (address in every lane)
                vop1(1, 1, 3),                  // v1 = s3
                vop2(37, 2, 2, 1),              // v2 = s2 + v1 = 96
                sopk(0, 0, 0),
                sopp(48, 0));                   // S_ENDPGM
        // Replace the placeholders with the two VDS and one SMEM instructions.
        code = new ArrayList<>(code.subList(0, 10));
        addAll(code, vds(13, 4, 2, 0));         // DS_STORE_B32 [v4] = v2
        addAll(code, smem(0, 6, 5, 0, 124));    // s6 = S_LOAD_B32 [s10:s11]
        code.add(sopk(0, 0, 0));
        code.add(sopp(48, 0));

        Rdna4Cpu cpu = run(code);
        assertEquals(12, cpu.register(2));
        assertEquals(84, cpu.register(3));
        assertEquals(96, cpu.register(6));
        assertEquals(96, cpu.vgpr(2, 0));
        assertEquals(96, cpu.vgpr(2, 31));
        assertEquals(0, cpu.exitCode());
    }

    @Test
    void vectorCompareBranchAndThreeInputOps() {
        List<Integer> code = words(
                vop1(1, 0, 133),                // v0 = inline 5
                vop1(1, 1, 131),                // v1 = inline 3
                vopc(76, 256, 1),               // V_CMP_GT_U32 vcc, v0, v1
                sopp(36, 1),                    // S_CBRANCH_VCCNZ +1 instruction
                sopk(0, 0, 99),                 // skipped
                sopk(0, 0, 42),                 // s0 = 42
                vop2(1, 2, 129, 1));            // V_CNDMASK_B32 v2, 1, v1 -> 3
        addAll(code, vop3(597, 3, 129, 130, 131)); // V_ADD3_U32 v3, 1, 2, 3
        addAll(code, vop3(528, 4, 256, 129, 130)); // V_BFE_U32 v4, v0, 1, 2
        addAll(code, vop3(523, 5, 130, 131, 129)); // V_MAD_U32_U24 v5, 2, 3, 1
        code.add(sopp(48, 0));

        Rdna4Cpu cpu = run(code);
        assertEquals(42, cpu.exitCode());
        assertEquals(3, cpu.vgpr(2, 0));
        assertEquals(3, cpu.vgpr(2, 31));
        assertEquals(6, cpu.vgpr(3, 0));
        assertEquals(2, cpu.vgpr(4, 0));
        assertEquals(7, cpu.vgpr(5, 0));
    }

    @Test
    void scalarFlagsShiftsAndBitOperations() {
        List<Integer> code = words(
                sopk(0, 0, -1),                 // s0 = 0xffffffff
                sopk(0, 1, 4),
                sop2(8, 2, 0, 1),               // S_LSHL_B32 s2 = -16
                sop1(8, 4, 1),                  // S_CTZ_I32_B32 s4 = 2
                sop1(10, 5, 1),                 // S_CLZ_I32_U32 s5 = 29
                sop1(4, 6, 1),                  // S_BREV_B32 s6 = 0x20000000
                sop2(0, 7, 0, 1),               // S_ADD_CO_U32 s7 = 3, SCC = 1
                sopk(0, 0, 0),
                sopp(48, 0));

        Rdna4Cpu cpu = run(code);
        assertEquals(0xFFFF_FFF0L, cpu.register(2));
        assertEquals(2, cpu.register(4));
        assertEquals(29, cpu.register(5));
        assertEquals(0x2000_0000, cpu.register(6));
        assertEquals(3, cpu.register(7));
        assertEquals(1, cpu.scc());
        assertEquals(0, cpu.exitCode());
    }
}
