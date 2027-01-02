#!/usr/bin/env python3
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.
"""Write a random Xtensa program that dumps its registers after every block.

Usage: xtensa-random.py SEED WRITE_NUMBER EXIT_NUMBER OUTPUT
cpucompat uses system calls 64 and 93; Linux on Xtensa (QEMU) uses 13 and 118.
"""

import random
import struct
import sys

seed, NW, NX, out = int(sys.argv[1]), int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
R = random.Random(seed)
BASE = 0x401000
DATA = 0x600000
rrr = lambda op2, op1, r, s, t: (op2 << 20) | (op1 << 16) | (r << 12) | (s << 8) | (t << 4)
rri8 = lambda r, s, t, i: ((i & 255) << 16) | (r << 12) | (s << 8) | (t << 4) | 2


def movi(t, v):
    return rri8(10, (v >> 8) & 15, t, v)


NLIT = 64
lits = [DATA] + [
    R.choice(
        [
            0,
            1,
            0xFFFFFFFF,
            0x80000000,
            0x7FFFFFFF,
            R.getrandbits(32),
            R.getrandbits(32),
            R.getrandbits(8),
        ]
    )
    for _ in range(NLIT - 1)
]
code = []
START = BASE + 4 + 4 * NLIT


def pc():
    return START + 3 * len(code)


def l32r(t, i):
    code.append((((BASE + 4 + 4 * i - ((pc() + 3) & ~3)) >> 2) & 0xFFFF) << 8 | (t << 4) | 1)


D = [0] + list(range(2, 16))
l32r(1, 0)
for i in D:
    l32r(i, 1 + i)


def one():
    r, s, t = R.choice(D), R.randrange(16), R.randrange(16)
    k = R.randrange(13)
    if k < 4:
        return rrr(R.choice([1, 2, 3, 8, 9, 10, 11, 12, 13, 14, 15]), 0, r, s, t)
    if k == 4:
        return rrr(6, 0, r, R.randrange(2), t)
    if k == 5:
        return rrr(R.randrange(2), 1, r, s, R.randrange(1, 16))
    if k == 6:
        return rrr(R.choice([2, 3]), 1, r, s, t)
    if k == 7:
        return rrr(4, 1, r, s, t)
    if k == 8:
        return rrr(R.randrange(16), R.choice([4, 5]), r, s, t)
    if k == 9:
        return R.choice(
            [
                movi(r, R.getrandbits(12)),
                rri8(12, s, r, R.getrandbits(8)),
                rri8(13, s, r, R.getrandbits(8)),
            ]
        )
    if k == 10:
        return rri8(R.choice([0, 1, 2, 9]), 1, r, R.randrange(32, 60))
    if k == 11:
        return rri8(R.choice([4, 5, 6]), 1, t, R.randrange(32, 60))
    return R.choice([0x20F0, 0x20C0, 0x2000, 0x2010, 0x2020, 0x2030, 0x20D0])


for blk in range(150):
    for _ in range(25):
        if R.random() < 0.3:  # a taken branch skips one instruction: target = pc+4+2
            s, t = R.randrange(16), R.randrange(16)
            k = R.randrange(4)
            code.append(
                [
                    (2 << 16) | (R.randrange(16) << 12) | (s << 8) | (t << 4) | 7,
                    (2 << 16) | (R.randrange(16) << 12) | (s << 8) | (R.randrange(4) << 6) | 0x26,
                    (2 << 12) | (s << 8) | (R.randrange(4) << 6) | 0x16,
                    (2 << 16) | (R.randrange(16) << 12) | (s << 8) | (R.choice([2, 3]) << 6) | 0x36,
                ][k]
            )
            code.append(rri8(12, s, R.choice(D), R.getrandbits(8)))
        else:
            code.append(one())
    if blk % 10 == 5:  # backward BNEZ loop on a3
        code.append(movi(3, 5))
        code.append(rri8(12, 2, 2, 7))
        code.append(rri8(12, 3, 3, -1))
        code.append(((-10 & 0xFFF) << 12) | (3 << 8) | (1 << 6) | 0x16)
    if blk % 10 == 7:  # CALL0 over a skipped instruction to an aligned target
        while (pc() + 6) % 4:
            code.append(0x20F0)
        ln = pc()
        code.append(((((ln + 6) - ((ln & ~3) + 4)) >> 2) & 0x3FFFF) << 6 | 5)
        code.append(movi(5, 9))
        code.append(rri8(12, 0, 4, 1))
    for i in range(16):
        code.append(rri8(6, 1, i, i))
    code += [movi(2, NW), movi(6, 1), rrr(2, 0, 3, 1, 1), movi(4, 240), 0x5000]
    for i in D:
        code.append(rri8(2, 1, i, i))
code += [movi(2, NX), movi(6, 42), 0x5000]
blob = (
    struct.pack("<I", (((START - (BASE + 4)) << 6) | 6))
    + b"".join(struct.pack("<I", l) for l in lits)
    + b"".join(struct.pack("<I", c & 0xFFFFFF)[:3] for c in code)
)
eh = struct.pack(
    "<16sHHIIIIIHHHHHH", b"\x7fELF\1\1\1" + b"\0" * 9, 2, 94, 1, BASE, 52, 0, 0, 52, 32, 2, 0, 0, 0
)
off = 0x1000
ph = struct.pack("<8I", 1, off, BASE, BASE, len(blob), len(blob), 5, 0x1000) + struct.pack(
    "<8I", 1, 0, DATA, DATA, 0, 0x1000, 6, 0x1000
)
open(out, "wb").write((eh + ph).ljust(off, b"\0") + blob)
