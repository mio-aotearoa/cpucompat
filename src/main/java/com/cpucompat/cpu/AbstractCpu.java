/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import com.cpucompat.memory.Memory;
import com.cpucompat.sys.SyscallHandler;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/** State and helpers shared by all interpreters. */
public abstract class AbstractCpu implements Cpu {
    protected final Memory memory;
    protected final SyscallHandler syscalls;
    protected long pc;
    private RegionRunner regions;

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

    /** Lets {@link #run} hand hot loops to compiled code. */
    public final void setRegions(RegionRunner regions) {
        this.regions = regions;
    }

    protected final RegionRunner regions() {
        return regions;
    }

    /** Bits of pc that are significant for this guest. */
    public long pcMask() {
        return -1L;
    }

    /** True when {@link #decodeForRegion} is implemented. */
    public boolean supportsRegions() {
        return false;
    }

    /**
     * Decodes the instruction at an address for use in a compiled region, or returns
     * null if it must always be interpreted. CPUs without region support return null.
     */
    public RegionInstruction decodeForRegion(long at) {
        return null;
    }

    /** Returns a copy of the registers for {@link #executeInRegion}. */
    public CpuState enterRegion() {
        throw new UnsupportedOperationException();
    }

    /** Makes a state returned by {@link #enterRegion} the current one. */
    public void leaveRegion(CpuState state) {
        throw new UnsupportedOperationException();
    }

    /** Executes an instruction returned by {@link #decodeForRegion}, updating pc like {@link #step}. */
    public void executeInRegion(CpuState state, RegionInstruction instruction) {
        throw new UnsupportedOperationException();
    }

    /** Runs the hot instruction loop on the concrete CPU instance. */
    public long run(long maxSteps) {
        return regions == null ? interpret(maxSteps) : runWithRegions(maxSteps);
    }

    private long runWithRegions(long maxSteps) {
        long limit = maxSteps > 0 ? maxSteps : Long.MAX_VALUE;
        long steps = 0;
        while (!halted()) {
            if (steps >= limit) {
                return -1;
            }
            long at = pc();
            step();
            steps++;
            if (pc() <= at) { // a backward jump may close a loop
                steps += regions.run(limit - steps);
            }
        }
        return steps;
    }

    private long interpret(long maxSteps) {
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

    @TruffleBoundary
    protected CpuException illegal(long instruction, long at) {
        return new CpuException(String.format("illegal %s instruction 0x%08x at 0x%x",
                arch().displayName(), instruction & 0xFFFF_FFFFL, at));
    }

    @TruffleBoundary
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
