/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

/** Instruction set architectures supported by the interpreter. */
public enum Arch {
    X86_64("x86-64", 62, 64, true),
    X86_32("x86-32", 3, 32, true),
    AARCH64("AArch64", 183, 64, true),
    ARM32("ARMv7", 40, 32, true),
    RISCV64("RISC-V 64", 243, 64, true),
    RISCV32("RISC-V 32", 243, 32, true),
    RISCV128("RISC-V 128", 243, 128, true),
    PPC32("PowerPC", 20, 32, false),
    PPC64_BE("PowerPC 64", 21, 64, false),
    PPC64_LE("PowerPC 64 LE", 21, 64, true),
    XTENSA("Xtensa", 94, 32, true),
    PI32V2("pi32v2", 241, 32, true),
    X86_16("x86-16", 0, 16, true),
    RDNA4("RDNA 4", 0, 64, true),
    FDS("FDS", 0, 32, true);

    /** Custom ELF64 e_flags bit that selects RISC-V 128 (no official ELF class exists). */
    public static final int RISCV128_ELF_FLAG = 0x80;

    private final String displayName;
    private final int elfMachine;
    private final int addressBits;
    private final boolean littleEndian;

    Arch(String displayName, int elfMachine, int addressBits, boolean littleEndian) {
        this.displayName = displayName;
        this.elfMachine = elfMachine;
        this.addressBits = addressBits;
        this.littleEndian = littleEndian;
    }

    public String displayName() {
        return displayName;
    }

    public int elfMachine() {
        return elfMachine;
    }

    public int addressBits() {
        return addressBits;
    }

    public boolean littleEndian() {
        return littleEndian;
    }

    /** Maps an ELF machine and class (32 or 64) to an architecture. */
    public static Arch fromElf(int machine, int elfClassBits) {
        if (elfClassBits != 32 && elfClassBits != 64) {
            return null;
        }
        for (Arch arch : values()) {
            if (arch.addressBits == elfClassBits && arch.elfMachine == machine) {
                return arch;
            }
        }
        return null;
    }
}
