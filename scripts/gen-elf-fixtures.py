#!/usr/bin/env python3
"""Generate small static ELF64 hello-world fixtures for AArch64 and RISC-V 64.

The files are self-contained test binaries with one RWX PT_LOAD segment. They
only use the write and exit system calls documented in the README.
"""
import os
import struct

LOAD_BASE = 0x400000
ENTRY = 0x401000
PAGE = 0x1000


def build_elf(machine, code, data=b""):
    ident = b"\x7fELF" + bytes([2, 1, 1, 0]) + bytes(8)
    entry = ENTRY
    ehdr = struct.pack("<16sHHIQQQIHHHHHH", ident, 2, machine, 1, entry,
                       64, 0, 0, 64, 56, 1, 0, 0, 0)
    phdr = struct.pack("<IIQQQQQQ", 1, 7, 0, LOAD_BASE, LOAD_BASE, PAGE + len(code) + len(data),
                       PAGE + len(code) + len(data), PAGE)
    image = bytearray(ehdr + phdr)
    image += bytes(PAGE - len(image))
    image += code + data
    return bytes(image)


def build_elf32(machine, code, data=b""):
    ident = b"\x7fELF" + bytes([1, 1, 1, 0]) + bytes(8)
    ehdr = struct.pack("<16sHHIIIIIHHHHHH", ident, 2, machine, 1, ENTRY,
                       52, 0, 0, 52, 32, 1, 0, 0, 0)
    phdr = struct.pack("<IIIIIIII", 1, 0, LOAD_BASE, LOAD_BASE, PAGE + len(code) + len(data),
                       PAGE + len(code) + len(data), 7, PAGE)
    image = bytearray(ehdr + phdr)
    image += bytes(PAGE - len(image))
    image += code + data
    return bytes(image)


def aarch64_hello():
    msg = b"Hello from AArch64\n"
    code = [
        0xD2800020 | (1 << 5) | 0,  # movz x0, #1
        0,                           # adr x1, message (filled below)
        0xD2800000 | (len(msg) << 5) | 2,  # movz x2, #len
        0xD2800000 | (64 << 5) | 8,  # movz x8, #64 (write)
        0xD4000001,                  # svc #0
        0xD2800000,                  # movz x0, #0
        0xD2800000 | (93 << 5) | 8,  # movz x8, #93 (exit)
        0xD4000001,                  # svc #0
    ]
    msg_offset = len(code) * 4
    adr_offset = msg_offset - 4
    immlo = adr_offset & 3
    immhi = (adr_offset >> 2) & 0x7FFFF
    code[1] = 0x10000000 | (immlo << 29) | (immhi << 5) | 1
    return b"".join(struct.pack("<I", i) for i in code) + msg


def riscv_addi(rd, rs1, imm):
    return ((imm & 0xFFF) << 20) | (rs1 << 15) | (rd << 7) | 0x13


def riscv64_hello():
    msg = b"Hello from RISC-V 64\n"
    code = [0] * 9
    msg_offset = len(code) * 4
    code[0] = riscv_addi(10, 0, 1)                  # addi a0, zero, 1
    code[1] = (11 << 7) | 0x17                      # auipc a1, 0
    code[2] = riscv_addi(11, 11, msg_offset - 4)    # addi a1, a1, offset
    code[3] = riscv_addi(12, 0, len(msg))           # addi a2, zero, len
    code[4] = riscv_addi(17, 0, 64)                 # addi a7, zero, 64
    code[5] = 0x00000073                            # ecall
    code[6] = riscv_addi(10, 0, 0)                  # addi a0, zero, 0
    code[7] = riscv_addi(17, 0, 93)                 # addi a7, zero, 93
    code[8] = 0x00000073                            # ecall
    return b"".join(struct.pack("<I", i) for i in code) + msg


def main():
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "examples")
    os.makedirs(root, exist_ok=True)
    rv32 = riscv64_hello().replace(b"Hello from RISC-V 64\n", b"Hello from RISC-V 32\n")
    outputs = {
        "hello-aarch64.elf": build_elf(183, aarch64_hello()),
        "hello-riscv64.elf": build_elf(243, riscv64_hello()),
        "hello-riscv32.elf": build_elf32(243, rv32),
    }
    for name, image in outputs.items():
        path = os.path.join(root, name)
        with open(path, "wb") as f:
            f.write(image)
        print(f"wrote {path} ({len(image)} bytes)")


if __name__ == "__main__":
    main()
