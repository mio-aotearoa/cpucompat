/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cpucompat.Arch;
import com.cpucompat.cpu.aarch64.AArch64Cpu;
import com.cpucompat.cpu.pi32v2.Pi32V2Cpu;
import com.cpucompat.cpu.rdna4.Rdna4Cpu;
import com.cpucompat.cpu.riscv.Riscv128Cpu;
import com.cpucompat.cpu.x86.X86Cpu;
import com.cpucompat.cpu.x86.X86_16Cpu;
import com.cpucompat.memory.GuestMemoryLimitException;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import com.cpucompat.sys.SyscallHandler;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/** Regression tests for behaviour that the QEMU-checked programs do not reach. */
class CpuRegressionTest {
    private static final int CODE = 0x1000;
    private static final int STACK = 0x8000;

    private static SyscallHandler syscalls(Memory memory, boolean darwin) {
        return new SyscallHandler(memory, 0x9000, InputStream.nullInputStream(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), false, 64, darwin);
    }

    /** Loads little-endian code given as hex and runs the requested number of steps. */
    private static <T extends AbstractCpu> T run(BiFunction<Memory, SyscallHandler, T> factory,
                                                 String hex, int steps) {
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x8000);
        memory.writeBytes(CODE, HexFormat.of().parseHex(hex.replace(" ", "")));
        T cpu = factory.apply(memory, syscalls(memory, false));
        cpu.init(CODE, STACK);
        for (int i = 0; i < steps; i++) {
            cpu.step();
        }
        return cpu;
    }

    private static String words(int... words) {
        StringBuilder hex = new StringBuilder();
        for (int word : words) {
            hex.append(String.format("%08x", Integer.reverseBytes(word)));
        }
        return hex.toString();
    }

    // ---- x86-16

    @Test
    void x86_16HighByteRegisters() {
        // mov ax, 0x1234; mov ah, 0x56; mov ch, al
        assertEquals(0x5634, run(X86_16Cpu::new, "b83412 b456", 2).register(0));
        assertEquals(0x3400, run(X86_16Cpu::new, "b83412 88c5", 2).register(1));
    }

    @Test
    void x86_16ByteMultiplyAndDivide() {
        // mov ax, 0x00c8; mov cl, 3; mul cl
        assertEquals(600, run(X86_16Cpu::new, "b8c800 b103 f6e1", 3).register(0));
        // mov ax, 1000; mov cl, 7; div cl -> AL = 142, AH = 6
        assertEquals(0x068E, run(X86_16Cpu::new, "b8e803 b107 f6f1", 3).register(0));
        // mov ax, 1000; mov cl, 1; div cl -> the quotient does not fit
        assertThrows(CpuException.class, () -> run(X86_16Cpu::new, "b8e803 b101 f6f1", 3));
    }

    // ---- x86-64

    @Test
    void segmentPrefixesAreNotIgnored() { // mov rax, fs:[0x28]
        assertThrows(MemoryFault.class, () -> run(X86Cpu::new, "64488b042528000000", 1));
    }

    @Test
    void repeatedStringInstructionsHonourTheCount() {
        // mov ecx, 5; mov edi, 0x2000; mov al, 7; rep stosb
        X86Cpu cpu = run(X86Cpu::new, "b905000000 bf00200000 b007 f3aa", 4);
        assertEquals(0, cpu.register(1));
        assertEquals(0x2005, cpu.register(7));
    }

    // ---- RISC-V 128

    private static int rType(int funct7, int rs2, int rs1, int funct3, int rd) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | 0x33;
    }

    private static int addi(int rd, int rs1, int imm) {
        return (imm << 20) | (rs1 << 15) | (rd << 7) | 0x13;
    }

    @Test
    void riscv128HighMultiplySigns() {
        BigInteger ones = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);
        int[] code = {addi(1, 0, -1), addi(2, 0, -1), 0};
        code[2] = rType(1, 2, 1, 1, 3); // mulh: -1 * -1
        assertEquals(BigInteger.ZERO, run(Riscv128Cpu::new, words(code), 3).register128(3));
        code[2] = rType(1, 2, 1, 2, 3); // mulhsu: -1 * (2^128 - 1)
        assertEquals(ones, run(Riscv128Cpu::new, words(code), 3).register128(3));
        code[2] = rType(1, 2, 1, 3, 3); // mulhu
        assertEquals(ones.subtract(BigInteger.ONE), run(Riscv128Cpu::new, words(code), 3).register128(3));
    }

    @Test
    void riscv128JalrClearsOnlyBitZero() {
        int jalr = (0x101 << 20) | (1 << 15) | 0x67; // jalr x0, 0x101(x1)
        int lui = (1 << 12) | (1 << 7) | 0x37;       // lui x1, 1
        assertEquals(0x1100, run(Riscv128Cpu::new, words(lui, jalr), 2).pc());
    }

    // ---- RDNA 4

    private static int scalar(int op, int source) { // SOP1 with a literal
        return (int) run(Rdna4Cpu::new, words(0xBE80_00FF | (op << 8), source), 1).register(0);
    }

    @Test
    void rdna4CountLeadingSignBits() {
        assertEquals(1, scalar(12, 0x4000_0000));
        assertEquals(4, scalar(12, 0x0FFF_FFFF));
        assertEquals(4, scalar(12, 0xF000_0000));
        assertEquals(-1, scalar(12, 0));
        assertEquals(-1, scalar(12, -1));
    }

    @Test
    void rdna4ScalarBitfieldExtractWidths() {
        int bfe = 0x8000_0000 | (39 << 23) | (255 << 8) | 193; // s_bfe_i32 s0, -1, literal
        assertEquals(-1, (int) run(Rdna4Cpu::new, words(bfe, 32 << 16), 1).register(0));
        int bfeUnsigned = 0x8000_0000 | (38 << 23) | (255 << 8) | 193;
        assertEquals(0xFF, (int) run(Rdna4Cpu::new, words(bfeUnsigned, (8 << 16) | 4), 1).register(0));
    }

    // ---- pi32v2, expected values recorded on hardware by tidelands/pi32v2-isa

    @Test
    void pi32v2SignExtendsImmediates() { // r15 = -1
        assertEquals(0xFFFF_FFFFL, run(Pi32V2Cpu::new, "4fe0ffff", 1).register(15));
    }

    @Test
    void pi32v2SaturatingShift() {
        // r0 = 0x05eb8165; r1 = 8; r0 <<<= r1
        assertEquals(0x7FFF_FFFFL,
                run(Pi32V2Cpu::new, "c0ff6581eb05 4128 181a", 3).register(0));
    }

    // ---- shared layers

    @Test
    void darwinErrorsUseTheCarryFlag() {
        Memory memory = Memory.create();
        memory.mapRegion(CODE, 0x1000);
        memory.writeBytes(CODE, HexFormat.of().parseHex(words(
                0xD280_0090,    // mov x16, #4 (write)
                0xD280_0C60,    // mov x0, #99 (bad descriptor)
                0xD400_1001,    // svc #0x80
                0x9A9F_37E1))); // cset x1, cs
        AArch64Cpu cpu = new AArch64Cpu(memory, syscalls(memory, true));
        cpu.init(CODE, STACK);
        for (int i = 0; i < 4; i++) {
            cpu.step();
        }
        assertEquals(SyscallHandler.EBADF, cpu.register(0));
        assertEquals(1, cpu.register(1));
    }

    @Test
    void guestMemoryIsLimited() {
        Memory memory = Memory.create();
        assertThrows(GuestMemoryLimitException.class,
                () -> memory.mapRegion(0x1_0000_0000L, Memory.MAX_MAPPED_BYTES + Memory.PAGE_SIZE));
        assertFalse(memory.isMapped(0x1_0000_0000L));
        long result = syscalls(memory, false).dispatch(Arch.RISCV64, 222,
                0, Long.MAX_VALUE / 2, 3, 0x22, -1, 0);
        assertEquals(-SyscallHandler.ENOMEM, result);
    }

    @Test
    void fixedMappingsReplaceOldContents() {
        Memory memory = Memory.create();
        memory.mapRegion(0x10000, 0x1000);
        memory.write8(0x10010, 0xAA);
        SyscallHandler handler = syscalls(memory, false);
        assertEquals(0x10000, handler.dispatch(Arch.RISCV64, 222, 0x10000, 0x1000, 3, 0x32, -1, 0));
        assertEquals(0, memory.read8(0x10010));
        assertEquals(-SyscallHandler.EINVAL,
                handler.dispatch(Arch.RISCV64, 222, 0x10010, 0x1000, 3, 0x32, -1, 0));
        assertTrue(handler.dispatch(Arch.RISCV64, 222, 0, 0x1000, 3, 0x22, -1, 0) > 0);
    }

    @Test
    void sixteenBitHeapGrowsUpToTheStack() {
        Memory memory = Memory.create();
        memory.mapRegion(0, 0x10000);
        SyscallHandler handler = new SyscallHandler(memory, 0x2000, InputStream.nullInputStream(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), false, 16, false);
        assertEquals(0x2000, handler.dispatch(Arch.X86_16, 45, 0));
        assertEquals(0x3000, handler.dispatch(Arch.X86_16, 45, 0x3000));
        assertEquals(0x3000, handler.dispatch(Arch.X86_16, 45, 0xFFF0));
        assertEquals(-SyscallHandler.ENOMEM,
                handler.dispatch(Arch.X86_16, 192, 0, 0x1000, 3, 0x22, -1, 0));
    }
}
