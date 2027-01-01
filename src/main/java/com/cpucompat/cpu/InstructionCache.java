/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import com.cpucompat.memory.Memory;

/**
 * Direct-mapped cache of fixed-width instruction words keyed by guest PC.
 * The executable-page version check invalidates entries after code writes.
 */
public final class InstructionCache {
    private static final int SIZE = 16384;
    private final long[] pcs = new long[SIZE];
    private final long[] versions = new long[SIZE];
    private final int[] words = new int[SIZE];

    public InstructionCache() {
        java.util.Arrays.fill(pcs, Long.MIN_VALUE);
    }

    public long fetch32(Memory memory, long at) {
        long version = memory.codeVersion(at);
        if (version < 0) {
            return memory.read32(at);
        }
        int slot = (int) (at >>> 2) & (SIZE - 1);
        if (pcs[slot] == at && versions[slot] == version) {
            return words[slot] & 0xFFFF_FFFFL;
        }
        long insn = memory.read32(at);
        pcs[slot] = at;
        versions[slot] = version;
        words[slot] = (int) insn;
        return insn;
    }

    public long fetch32BE(Memory memory, long at) {
        long version = memory.codeVersion(at);
        if (version < 0) {
            return memory.read32BE(at);
        }
        int slot = (int) (at >>> 2) & (SIZE - 1);
        if (pcs[slot] == at && versions[slot] == version) {
            return words[slot] & 0xFFFF_FFFFL;
        }
        long insn = memory.read32BE(at);
        pcs[slot] = at;
        versions[slot] = version;
        words[slot] = (int) insn;
        return insn;
    }
}
