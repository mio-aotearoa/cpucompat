/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;

/** State and helpers shared by all interpreters. */
public abstract class AbstractCpu implements Cpu {
    protected final Memory memory;
    protected final SyscallHandler syscalls;
    protected long pc;

    protected AbstractCpu(Memory memory, SyscallHandler syscalls) {
        this.memory = memory;
        this.syscalls = syscalls;
    }

    @Override
    public long pc() {
        return pc;
    }

    @Override
    public boolean halted() {
        return syscalls.isHalted();
    }

    @Override
    public int exitCode() {
        return syscalls.exitCode();
    }

    /** Runs the hot instruction loop on the concrete CPU instance. */
    public final long run(long maxSteps) {
        long steps = 0;
        while (!halted()) {
            if (maxSteps > 0 && steps >= maxSteps) {
                return -1;
            }
            step();
            steps++;
        }
        return steps;
    }

    protected CpuException illegal(long instruction, long at) {
        return new CpuException(String.format("illegal %s instruction 0x%08x at 0x%x",
                arch().displayName(), instruction & 0xFFFF_FFFFL, at));
    }

    protected CpuException unsupported(long instruction, long at) {
        return new CpuException(String.format("unsupported %s instruction 0x%08x at 0x%x",
                arch().displayName(), instruction & 0xFFFF_FFFFL, at));
    }

    protected static long u32(long value) {
        return value & 0xFFFF_FFFFL;
    }

    protected static long sx(long value, int bits) {
        int shift = 64 - bits;
        return (value << shift) >> shift;
    }

    protected static long mask(int bits) {
        return bits == 64 ? -1L : (1L << bits) - 1;
    }
}
