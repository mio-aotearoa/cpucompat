#!/usr/bin/env python3
"""Generate hello-world fixtures for the newer CPU cores.

This script writes:
  examples/hello-xtensa.elf
  examples/hello-ppc64.elf
  examples/hello-ppc64le.elf
  examples/hello-riscv128.elf
  examples/hello-x86_16.bin
  examples/hello-rdna4.bin
  examples/hello-fds.bin

The pi32v2 fixture is built with the reference assembler/linker from
tidelands/pi32v2-isa; see README.md.
"""
import os
import struct

LOAD_BASE = 0x400000
ENTRY = 0x401000
PAGE = 0x1000


def build_elf32(machine, code, data=b"", entry=ENTRY, base=LOAD_BASE, flags=0):
    ident = b"\x7fELF" + bytes([1, 1, 1, 0]) + bytes(8)
    size = PAGE + len(code) + len(data)
    ehdr = struct.pack("<16sHHIIIIIHHHHHH", ident, 2, machine, 1, entry,
                       52, 0, flags, 52, 32, 1, 0, 0, 0)
    phdr = struct.pack("<IIIIIIII", 1, 0, base, base, size, size, 7, PAGE)
    image = bytearray(ehdr + phdr)
    image += bytes(PAGE - len(image))
    image += code + data
    return bytes(image)


def build_elf64(machine, code, data=b"", entry=ENTRY, base=LOAD_BASE, flags=0, little=True):
    ident = b"\x7fELF" + bytes([2, 1 if little else 2, 1, 0]) + bytes(8)
    size = PAGE + len(code) + len(data)
    end = "<" if little else ">"
    ehdr = struct.pack(end + "16sHHIQQQIHHHHHH", ident, 2, machine, 1, entry,
                       64, 0, flags, 64, 56, 1, 0, 0, 0)
    phdr = struct.pack(end + "IIQQQQQQ", 1, 7, 0, base, base, size, size, PAGE)
    image = bytearray(ehdr + phdr)
    image += bytes(PAGE - len(image))
    image += code + data
    return bytes(image)


def xtensa_word(insn):
    return struct.pack("<I", insn)[:3]


def xtensa_hello():
    msg = b"Hello from Xtensa\n"
    words = []

    def movi(reg, value):
        value &= 0xFFF
        # MOVI: op0=2, r=10, t=reg, imm12b=(s<<8)|imm8
        imm8 = value & 0xFF
        high = (value >> 8) & 0xF
        return 2 | (reg << 4) | (high << 8) | (10 << 12) | (imm8 << 16)

    code_words = []
    code_words.append(movi(2, 64))       # a2 = write
    code_words.append(movi(6, 1))        # a6 = fd 1
    l32r_index = len(code_words)
    code_words.append(0)                 # a3 = message (L32R)
    code_words.append(movi(4, len(msg))) # a4 = length
    code_words.append(0x5000)            # syscall
    code_words.append(movi(2, 93))       # a2 = exit
    code_words.append(movi(6, 0))        # a6 = 0
    code_words.append(0x5000)            # syscall
    code_words.append(0x0080)            # ret
    code_bytes = b"".join(xtensa_word(w) for w in code_words)
    msg_addr = (ENTRY + len(code_bytes) + 4 + 3) & ~3
    literal_addr = (ENTRY + len(code_bytes) + 3) & ~3
    padding = literal_addr - (ENTRY + len(code_bytes))
    l32r_pc = ENTRY + 3 * l32r_index
    base = (l32r_pc + 3) & ~3
    offset = (literal_addr - base) // 4
    # L32R: op0=1, t=reg, imm16 at bits 23..8
    code_words[l32r_index] = 1 | (3 << 4) | ((offset & 0xFFFF) << 8)
    code_bytes = b"".join(xtensa_word(w) for w in code_words)
    return (code_bytes + b"\x00" * padding + struct.pack("<I", msg_addr)
            + b"\x00" * (msg_addr - (literal_addr + 4)) + msg)


def ppc_addi(rt, ra, imm):
    return (14 << 26) | (rt << 21) | (ra << 16) | (imm & 0xFFFF)


def ppc_addis(rt, ra, imm):
    return (15 << 26) | (rt << 21) | (ra << 16) | (imm & 0xFFFF)


def ppc_ori(ra, rs, imm):
    return (24 << 26) | (rs << 21) | (ra << 16) | (imm & 0xFFFF)


def ppc_hello(little):
    msg = b"Hello from PowerPC 64\n" if not little else b"Hello from PowerPC 64 LE\n"
    words = []
    words.append(ppc_addi(0, 0, 4))      # r0 = write
    words.append(ppc_addi(3, 0, 1))      # r3 = fd 1
    msg_addr = ENTRY + 11 * 4
    words.append(ppc_addis(4, 0, (msg_addr >> 16) & 0xFFFF))
    words.append(ppc_ori(4, 4, msg_addr & 0xFFFF))
    words.append(ppc_addi(5, 0, len(msg)))  # r5 = len
    words.append(17 << 26)               # sc
    words.append(ppc_addi(0, 0, 1))      # exit
    words.append(ppc_addi(3, 0, 0))
    words.append(17 << 26)               # sc
    words.append(ppc_addi(3, 0, 0))
    words.append((18 << 26) | 4)         # b . (loop, never reached)
    code = b"".join(struct.pack("<I" if little else ">I", w) for w in words)
    return code + msg


def riscv_addi(rd, rs1, imm):
    return ((imm & 0xFFF) << 20) | (rs1 << 15) | (rd << 7) | 0x13


def riscv128_hello():
    msg = b"Hello from RISC-V 128\n"
    words = [0] * 9
    msg_offset = len(words) * 4
    words[0] = riscv_addi(10, 0, 1)
    words[1] = (11 << 7) | 0x17
    words[2] = riscv_addi(11, 11, msg_offset - 4)
    words[3] = riscv_addi(12, 0, len(msg))
    words[4] = riscv_addi(17, 0, 64)
    words[5] = 0x00000073
    words[6] = riscv_addi(10, 0, 0)
    words[7] = riscv_addi(17, 0, 93)
    words[8] = 0x00000073
    code = b"".join(struct.pack("<I", w) for w in words)
    return code + msg


def x86_16_hello():
    msg = b"Hello from x86-16\n"
    code = bytearray()
    load = 0x100
    # Placeholder for msg address in CX, computed after code length is known.
    code += bytes([0xB8, 4, 0])          # mov ax, 4 (write)
    code += bytes([0xBB, 1, 0])          # mov bx, 1
    code += bytes([0xB9, 0, 0])          # mov cx, msg (patched below)
    code += bytes([0xBA, len(msg), 0])   # mov dx, len
    code += bytes([0xCD, 0x80])          # int 0x80
    code += bytes([0xB8, 1, 0])          # mov ax, 1 (exit)
    code += bytes([0x31, 0xDB])          # xor bx, bx
    code += bytes([0xCD, 0x80])          # int 0x80
    msg_addr = load + len(code)
    code[7:9] = struct.pack("<H", msg_addr)
    entry = load
    header = b"X16\0" + struct.pack("<III", entry, load, len(code) + len(msg))
    return header + bytes(code) + msg


def rdna4_sopk(op, sdst, simm):
    return 0xB0000000 | (op << 23) | (sdst << 16) | (simm & 0xFFFF)


def rdna4_sopp(op, simm=0):
    return 0xBF800000 | (op << 16) | (simm & 0xFFFF)


def rdna4_hello():
    msg = b"Hello from RDNA 4\n"
    load = 0x1000
    # S_MOVK_I32 s0, 64 (write); s1 = 1; s2 = message; s3 = length.
    words = [
        rdna4_sopk(0, 0, 64),
        rdna4_sopk(0, 1, 1),
        rdna4_sopk(0, 2, 0),
        rdna4_sopk(0, 3, len(msg)),
        rdna4_sopp(63),             # project S_SYSCALL extension
        rdna4_sopk(0, 0, 93),       # exit
        rdna4_sopk(0, 1, 0),
        rdna4_sopp(63),
        rdna4_sopp(48),             # S_ENDPGM
    ]
    msg_addr = load + len(words) * 4
    words[2] = rdna4_sopk(0, 2, msg_addr)
    code = b"".join(struct.pack("<I", w) for w in words)
    header = b"RDNA" + struct.pack("<III", load, load, len(code) + len(msg))
    return header + code + msg


def fds_hello():
    message = b"Hello from FDS\n"
    load = 0x200
    # ABS loads GR1, MLD copies it to the memory-mapped GR2-GR4.
    words = [0x8001, 0x4FC1, 0x8000, 0x4FC2, 0x8000 | len(message), 0x4FC3,
             0x8040, 0xFFFF, 0x8000, 0x4FC1, 0x805D, 0xFFFF]
    words[2] |= load // 2 + len(words)
    payload = struct.pack(f"<{len(words)}H", *words) + message
    payload += bytes(len(payload) % 2)
    return struct.pack("<4sIII", b"FDS\0", load, load, len(payload)) + payload


def main():
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "examples")
    os.makedirs(root, exist_ok=True)
    outputs = {
        "hello-xtensa.elf": build_elf32(94, xtensa_hello()),
        "hello-ppc64.elf": build_elf64(21, ppc_hello(False), little=False),
        "hello-ppc64le.elf": build_elf64(21, ppc_hello(True), flags=0, little=True),
        "hello-riscv128.elf": build_elf64(243, riscv128_hello(), flags=0x80),
        "hello-x86_16.bin": x86_16_hello(),
        "hello-rdna4.bin": rdna4_hello(),
        "hello-fds.bin": fds_hello(),
    }
    for name, image in outputs.items():
        path = os.path.join(root, name)
        with open(path, "wb") as f:
            f.write(image)
        print(f"wrote {path} ({len(image)} bytes)")


if __name__ == "__main__":
    main()
