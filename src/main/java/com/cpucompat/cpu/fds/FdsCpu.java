/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.fds;

import com.oracle.truffle.api.HostCompilerDirectives;
import com.cpucompat.Arch;
import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/**
 * Voyager Flight Data Subsystem (FDS) processor from JPL memo MJS 2.64A,
 * "MJS FDS Processor Architecture and Instruction Set" (J. Wooddell, 1974).
 *
 * <p>The core uses 16-bit words, a 12-bit program address register (4K program
 * words), 16K words of data memory for auto-indexed pointers, and 128
 * memory-mapped special registers at word addresses 0xF80-0xFFF. It implements
 * the 36 instructions in Figure 2: JMP, SRB, EXC, WAT, ABS, MLD, MRD, SWI,
 * PWD, SWO, ADD, LXR, AND, LOR, SUB, SLC, SKP, ISP, DSP, SKZ, ISZ, DSZ, SKO,
 * SKC, SRS, SLS, SRR, ARS, LRS, LLS, LRR, MCX, SKE, OUT, AML and AMR.
 *
 * <p>The memo does not define the condition for MCX. This implementation adds
 * VALUE to the index register when the index register is non-zero and leaves
 * zero unchanged. External I/O (serial, parallel and discrete) is accepted as
 * a no-op. WAT is a delay no-op because there is no periodic interrupt timer.
 *
 * <p>The core loads a flat {@code FDS\0} image with 16-bit little-endian words.
 * System calls use a project extension: {@code OUT} with block 15, all five
 * lines set and index 7 (word 0xFFFF) is {@code S_SYSCALL}. GR1 holds the
 * asm-generic Linux call number and GR2-GR4 hold the arguments; the result is
 * stored in GR1. Buffer arguments are FDS word addresses.
 */
public final class FdsCpu extends AbstractCpu {
    public static final int MEMORY_WORDS = 0x4000;
    public static final int SPECIAL_REGISTER_BASE = 0xF80;
    public static final int GENERAL_REGISTER_BASE = 0x40;
    public static final int RETURN_REGISTER_INDEX = 128;
    public static final int CARRY_REGISTER_INDEX = 129;
    public static final int OVERFLOW_REGISTER_INDEX = 130;
    private static final int SYSCALL_WORD = 0xFFFF;

    private int returnRegister;
    private boolean carry;
    private boolean overflow;

    public FdsCpu(Memory memory, SyscallHandler syscalls) {
        super(memory, syscalls);
    }

    @Override
    public Arch arch() {
        return Arch.FDS;
    }

    @Override
    public void init(long entry, long stackPointer) {
        pc = entry & 0x1FFEL;
        returnRegister = 0;
        carry = false;
        overflow = false;
    }

    @Override
    public long register(int index) {
        if (index >= 0 && index < 128) {
            return readSpecial(index) & 0xFFFFL;
        }
        if (index == RETURN_REGISTER_INDEX) {
            return returnRegister & 0xFFFFL;
        }
        if (index == CARRY_REGISTER_INDEX) {
            return carry ? 1 : 0;
        }
        if (index == OVERFLOW_REGISTER_INDEX) {
            return overflow ? 1 : 0;
        }
        throw new IllegalArgumentException("FDS register index " + index);
    }

    public int generalRegister(int number) {
        if (number < 1 || number > 16) {
            throw new IllegalArgumentException("FDS general register " + number);
        }
        return readSpecial(GENERAL_REGISTER_BASE + number - 1);
    }

    public int specialRegister(int index) {
        return readSpecial(index & 0x7F);
    }

    public int returnRegister() {
        return returnRegister & 0xFFFF;
    }

    private int readSpecial(int index) {
        return memory.read16((long) (SPECIAL_REGISTER_BASE + (index & 0x7F)) * 2);
    }

    private void writeSpecial(int index, int value) {
        memory.write16((long) (SPECIAL_REGISTER_BASE + (index & 0x7F)) * 2, value & 0xFFFF);
    }

    private int readWord(int wordAddress) {
        return memory.read16((long) (wordAddress & (MEMORY_WORDS - 1)) * 2);
    }

    private void writeWord(int wordAddress, int value) {
        memory.write16((long) (wordAddress & (MEMORY_WORDS - 1)) * 2, value & 0xFFFF);
    }

    private static boolean isPositive(int value) {
        return value != 0 && (value & 0x8000) == 0;
    }

    private static int indexRegisterOffset(int field) {
        return field == 0 ? GENERAL_REGISTER_BASE : 0x50 + (field - 1);
    }

    private static int memoryPointerOffset(int field) {
        return field == 0 ? GENERAL_REGISTER_BASE : 0x58 + (field - 1);
    }

    @Override
    @HostCompilerDirectives.BytecodeInterpreterSwitch
    public void step() {
        int wordPc = (int) (pc >>> 1) & 0x0FFF;
        int instruction = readWord(wordPc);
        int nextWordPc = (wordPc + 1) & 0x0FFF;
        boolean skip = false;
        int chain = 0;

        // EXC executes the addressed instruction in place; SRB stores a JMP
        // word and EXC-ing that word returns from a subroutine.
        while ((instruction >>> 12) == 0x2) {
            if (++chain > 8) {
                throw new CpuException("FDS EXC chain is too deep at word 0x"
                        + Integer.toHexString(wordPc));
            }
            instruction = readWord(instruction & 0x0FFF);
        }

        int opcode = instruction >>> 12;
        int address = instruction & 0x0FFF;
        switch (opcode) {
            case 0x0 -> { // JMP
                returnRegister = nextWordPc & 0x0FFF;
                nextWordPc = address;
            }
            case 0x1 -> // SRB: save RB
                    writeWord(address, returnRegister);
            case 0x2 -> throw illegal(instruction, wordPc * 2L);
            case 0x3 -> // WAT: wait cycle count (no timer in this user-mode core)
                    skip = false;
            case 0x4 -> // MLD: R1 to memory
                    writeWord(address, readSpecial(GENERAL_REGISTER_BASE));
            case 0x5 -> // MRD: memory to R1
                    writeSpecial(GENERAL_REGISTER_BASE, readWord(address));
            case 0x6 -> // SWI: no external serial inputs
                    writeSpecial(GENERAL_REGISTER_BASE, 0);
            case 0x7 -> {
                if ((instruction & 0x0800) != 0) {
                    executeParallelTransfer(instruction);
                } else {
                    // SWO: serial output has no host device.
                }
            }
            case 0x8 -> // ABS: load immediate address into R1
                    writeSpecial(GENERAL_REGISTER_BASE, address);
            case 0x9 -> skip = executeNineGroup(instruction);
            case 0xA -> executeAutoIndex(instruction);
            case 0xB -> skip = executeIndexCompare(instruction);
            case 0xC -> executeLongShift(instruction, 0xC);
            case 0xD -> executeLongShift(instruction, 0xD);
            case 0xE -> executeLongShift(instruction, 0xE);
            case 0xF -> executeOut(instruction);
            default -> throw illegal(instruction, wordPc * 2L);
        }

        int newWordPc = skip ? (wordPc + 2) & 0x0FFF : nextWordPc;
        pc = (long) newWordPc << 1;
    }

    private boolean executeNineGroup(int instruction) {
        int group = (instruction >>> 9) & 0x07;
        int op = (instruction >>> 4) & 0x01;
        int rbField = (instruction >>> 5) & 0x0F;
        int raField = instruction & 0x0F;
        int a = readSpecial(GENERAL_REGISTER_BASE + raField);
        int b = readSpecial(GENERAL_REGISTER_BASE + rbField);

        switch (group) {
            case 0 -> { // ADD / LXR
                if (op == 0) {
                    int result = a + b;
                    int value = result & 0xFFFF;
                    carry = result > 0xFFFF;
                    overflow = (((a ^ value) & (b ^ value)) & 0x8000) != 0;
                    writeSpecial(GENERAL_REGISTER_BASE + rbField, value);
                } else {
                    writeSpecial(GENERAL_REGISTER_BASE + rbField, a ^ b);
                }
                return false;
            }
            case 1 -> { // AND / LOR
                int result = op == 0 ? (a & b) : (a | b);
                writeSpecial(GENERAL_REGISTER_BASE + rbField, result);
                return false;
            }
            case 2, 3 -> {
                if (group == 2 && op == 0) { // SUB
                    int result = b - a;
                    int value = result & 0xFFFF;
                    carry = b < a;
                    overflow = (((b ^ a) & (b ^ value)) & 0x8000) != 0;
                    writeSpecial(GENERAL_REGISTER_BASE + rbField, value);
                    return false;
                }
                // SRS (group 2, bit 5 = 1), SLS (group 3, bit 5 = 0),
                // SRR (group 3, bit 5 = 1). The count field replaces R_B.
                int count = rbField == 0 ? 16 : rbField;
                int value = a & 0xFFFF;
                int result;
                if (group == 2) {
                    result = value >>> count;
                } else if (op == 0) {
                    result = (value << count) & 0xFFFF;
                } else {
                    int shift = count & 15;
                    result = shift == 0 ? value
                            : ((value >>> shift) | (value << (16 - shift))) & 0xFFFF;
                }
                writeSpecial(GENERAL_REGISTER_BASE + raField, result);
                return false;
            }
            case 4, 5 -> { // SLC
                int value = instruction & 0x03FF;
                return readSpecial(0x57) != value;
            }
            default -> {
                return executeSkipPattern(instruction);
            }
        }
    }

    private boolean executeSkipPattern(int instruction) {
        int pattern = (instruction >>> 7) & 0x1F;
        int index = instruction & 0x7F;
        int value = readSpecial(index);
        switch (pattern) {
            case 0x18 -> { // SKP
                return isPositive(value);
            }
            case 0x19 -> { // DSP
                value = (value - 1) & 0xFFFF;
                writeSpecial(index, value);
                return isPositive(value);
            }
            case 0x1A -> { // SKC
                boolean result = carry;
                carry = false;
                return result;
            }
            case 0x1B -> { // ISP
                value = (value + 1) & 0xFFFF;
                writeSpecial(index, value);
                return isPositive(value);
            }
            case 0x1C -> { // SKZ
                return value == 0;
            }
            case 0x1D -> { // DSZ
                value = (value - 1) & 0xFFFF;
                writeSpecial(index, value);
                return value == 0;
            }
            case 0x1E -> { // SKO
                boolean result = overflow;
                overflow = false;
                return result;
            }
            case 0x1F -> { // ISZ
                value = (value + 1) & 0xFFFF;
                writeSpecial(index, value);
                return value == 0;
            }
            default -> throw unsupported(instruction, pc);
        }
    }

    private void executeLongShift(int instruction, int opcode) {
        int count = (((instruction >>> 9) & 0x07) << 1) | ((instruction >>> 4) & 0x01);
        if (count == 0) {
            count = 16;
        }
        int rbField = (instruction >>> 5) & 0x0F;
        int raField = instruction & 0x0F;
        int high = readSpecial(GENERAL_REGISTER_BASE + raField);
        int low = readSpecial(GENERAL_REGISTER_BASE + rbField);

        if (opcode == 0xE && raField == rbField) { // ARS, short form
            int value = (short) high;
            writeSpecial(GENERAL_REGISTER_BASE + raField, value >> count);
            return;
        }

        int pair = (high << 16) | low;
        int result;
        if (opcode == 0xE) { // LRS
            result = pair >> count;
        } else if (opcode == 0xD) { // LLS
            result = pair << count;
        } else { // LRR
            int shift = count & 31;
            result = shift == 0 ? pair : (pair >>> shift) | (pair << (32 - shift));
        }
        writeSpecial(GENERAL_REGISTER_BASE + raField, (result >>> 16) & 0xFFFF);
        writeSpecial(GENERAL_REGISTER_BASE + rbField, result & 0xFFFF);
    }

    private void executeAutoIndex(int instruction) {
        int registerOffset = GENERAL_REGISTER_BASE + ((instruction >>> 5) & 0x3F);
        int pointerOffset = memoryPointerOffset(instruction & 0x1F);
        int pointer = readSpecial(pointerOffset);
        int address = pointer & (MEMORY_WORDS - 1);
        if ((instruction & 0x0800) == 0) { // AML: register to memory
            writeWord(address, readSpecial(registerOffset));
        } else { // AMR: memory to register
            writeSpecial(registerOffset, readWord(address));
        }
        writeSpecial(pointerOffset, (pointer + 1) & 0xFFFF);
    }

    private boolean executeIndexCompare(int instruction) {
        int irOffset = indexRegisterOffset(instruction & 0x07);
        int value = (instruction >>> 3) & 0xFF;
        int current = readSpecial(irOffset);
        if ((instruction & 0x0800) != 0) { // SKE
            return current == value;
        }
        // The 1974 memo leaves MCX's condition undefined. Use a guarded add.
        if (current != 0) {
            writeSpecial(irOffset, (current + value) & 0xFFFF);
        }
        return false;
    }

    private void executeParallelTransfer(int instruction) {
        int destination = (instruction >>> 5) & 0x3F;
        int source = instruction & 0x1F;
        int value;
        if (source < 16) {
            value = readSpecial(GENERAL_REGISTER_BASE + source);
        } else {
            value = 0; // Parallel inputs have no host device.
        }
        if (destination < 16) {
            writeSpecial(GENERAL_REGISTER_BASE + destination, value);
        } else if (destination >= 32) {
            // Parallel outputs have no host device.
        }
    }

    private void executeOut(int instruction) {
        if ((instruction & 0xFFFF) == SYSCALL_WORD) {
            int number = readSpecial(GENERAL_REGISTER_BASE);
            long arg0 = readSpecial(GENERAL_REGISTER_BASE + 1);
            long arg1 = readSpecial(GENERAL_REGISTER_BASE + 2);
            long arg2 = readSpecial(GENERAL_REGISTER_BASE + 3);
            // Guest buffer arguments are FDS word addresses; the shared
            // syscall layer addresses memory in bytes.
            long result = syscalls.dispatch(arch(), number, arg0,
                    number == 63 || number == 64 ? arg1 << 1 : arg1, arg2);
            writeSpecial(GENERAL_REGISTER_BASE, (int) result);
        }
        // Other OUT codes select the spacecraft's discrete outputs.
    }
}
