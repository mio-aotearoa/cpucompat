/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.cpu.RegionRunner;
import com.cpucompat.memory.Memory;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.TruffleSafepoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds hot guest code and runs it as Truffle call targets.
 *
 * <p>When the target of a backward jump becomes hot, the code that runs from there is
 * recorded while it is interpreted. The recorded instructions and the jumps between them
 * form a region, a control flow graph that {@link RegionRootNode} executes and Truffle
 * compiles in the background. The normal interpreter keeps running until the compiled code
 * is ready. A region is left when execution takes a path that was not recorded. Such paths
 * are added when they become hot, and the previous version stays in use until the larger
 * one is compiled.
 */
final class Regions implements RegionRunner {
    /** Larger regions leave less often, but take seconds to compile. */
    private static final int MAX_INSTRUCTIONS = 400;
    private static final int MAX_RECORDED_STEPS = 500_000;
    private static final int MAX_VERSIONS = 16;
    private static final int MAX_INVALIDATIONS = 4;
    private static final int TABLE_SIZE = 4096;
    /** Visits between two checks whether a new version is compiled. */
    private static final int POLL_INTERVAL = 64;
    /** Bounds the time between two safepoint polls. */
    private static final long MAX_STEPS_PER_CALL = 500_000_000;

    /** State of one address that is the target of a backward jump or of a region exit. */
    private static final class Head {
        final long pc;
        int count;
        int invalidations;
        Region region;

        Head(long pc) {
            this.pc = pc;
        }
    }

    /** One recorded instruction and the instructions that followed it. */
    static final class Recorded {
        final RegionInstruction instruction;
        final List<Recorded> successors = new ArrayList<>(2);
        int index;

        Recorded(RegionInstruction instruction) {
            this.instruction = instruction;
        }
    }

    /** One compiled form of a region. */
    private static final class Version {
        final CallTarget target;
        final Set<Long> entries;

        Version(CallTarget target, Set<Long> entries) {
            this.target = target;
            this.entries = entries;
        }
    }

    private static final class Region {
        final Map<Long, Recorded> instructions = new HashMap<>();
        final Set<Recorded> entries = new LinkedHashSet<>();
        /** Code versions of all pages that hold recorded instructions. */
        final Map<Long, Long> pageVersions = new HashMap<>();
        long generation;
        boolean invalid;
        /** Instructions, jumps or entries were added since the last version was made. */
        boolean changed;
        int versions;
        int visits;
        Version installed;
        Version pending;
    }

    private final CpuLanguage language;
    private final AbstractCpu cpu;
    private final Memory memory;
    private final long pcMask;
    private final int threshold;
    private final boolean interpretRegions;
    private final RegionState state = new RegionState();
    private final Head[] table = new Head[TABLE_SIZE];
    private final Map<Long, Head> heads = new HashMap<>();
    /** The first region that contains an address. */
    private final Map<Long, Region> owners = new HashMap<>();
    /** The newest region. Code that becomes hot later is usually part of the same loops. */
    private Region newest;

    /**
     * @param interpretRegions runs regions that are not compiled, which is slower than the
     *                         normal interpreter but needs no optimizing runtime
     */
    Regions(CpuLanguage language, AbstractCpu cpu, Memory memory, int threshold, boolean interpretRegions) {
        this.language = language;
        this.cpu = cpu;
        this.memory = memory;
        this.pcMask = cpu.pcMask();
        this.threshold = threshold;
        this.interpretRegions = interpretRegions;
    }

    private Head head(long pc) {
        int slot = (int) (pc ^ (pc >>> 12)) & (TABLE_SIZE - 1);
        Head head = table[slot];
        if (head == null || head.pc != pc) {
            head = heads.computeIfAbsent(pc, Head::new);
            table[slot] = head;
        }
        return head;
    }

    @Override
    public long run(long maxSteps) {
        long steps = 0;
        Region left = null; // the region that was just exited, if any
        while (!cpu.halted()) {
            Head head = head(cpu.pc() & pcMask);
            Region region = head.region;
            if (region != null && !isValid(region)) {
                head.region = region = null;
                head.count = 0;
                head.invalidations++;
            }
            if (region == null) {
                if (head.invalidations > MAX_INVALIDATIONS || ++head.count < threshold) {
                    return steps;
                }
                head.count = 0;
                return steps + makeRegion(head, left, maxSteps - steps);
            }
            Version version = select(region, head.pc);
            // A region only checks its step limit on backward jumps.
            long allowed = Math.min(maxSteps - steps, MAX_STEPS_PER_CALL) - region.instructions.size();
            if (version == null || allowed <= 0) {
                return steps;
            }
            state.entry = head.pc;
            state.executed = false;
            state.steps = 0;
            state.limit = allowed;
            state.generation = memory.codeGeneration();
            version.target.call();
            if (!state.executed) {
                return steps; // not compiled yet
            }
            if (version == region.pending) {
                region.installed = version;
                region.pending = null;
            }
            steps += state.steps;
            left = region;
            TruffleSafepoint.poll(null);
        }
        return steps;
    }

    /** Returns the version to call for an entry, or null to continue in the interpreter. */
    private Version select(Region region, long pc) {
        if (region.pending == null && region.changed && region.versions < MAX_VERSIONS) {
            region.pending = makeVersion(region);
        }
        if (region.pending != null && region.pending.entries.contains(pc)
                && (interpretRegions || region.visits++ < 2 || region.visits % POLL_INTERVAL == 0)) {
            return region.pending;
        }
        Version installed = region.installed;
        return installed != null && installed.entries.contains(pc) ? installed : null;
    }

    private Version makeVersion(Region region) {
        region.changed = false;
        region.versions++;
        region.visits = 0;
        Set<Long> entries = new LinkedHashSet<>();
        for (Recorded entry : region.entries) {
            entries.add(entry.instruction.address);
        }
        return new Version(new RegionRootNode(language, cpu, memory, state, region.entries,
                interpretRegions).getCallTarget(), entries);
    }

    private boolean isValid(Region region) {
        long generation = memory.codeGeneration();
        if (region.generation != generation && !region.invalid) {
            for (Map.Entry<Long, Long> page : region.pageVersions.entrySet()) {
                if (memory.codeVersion(page.getKey()) != page.getValue()) {
                    region.invalid = true;
                    for (Long address : region.instructions.keySet()) {
                        owners.remove(address, region);
                    }
                    return false;
                }
            }
            region.generation = generation;
        }
        return !region.invalid;
    }

    private static boolean canGrow(Region region) {
        return region.versions < MAX_VERSIONS && region.instructions.size() < MAX_INSTRUCTIONS;
    }

    /** Makes a hot address the entry of a region and returns how many instructions ran meanwhile. */
    private long makeRegion(Head head, Region left, long maxSteps) {
        Region region = owners.get(head.pc);
        long steps = 0;
        if (region == null || !isValid(region) || region.versions >= MAX_VERSIONS) {
            if (left != null && isValid(left) && canGrow(left)) {
                region = left;
            } else if (newest != null && isValid(newest) && canGrow(newest)) {
                region = newest;
            } else {
                region = newest = new Region();
                region.generation = memory.codeGeneration();
            }
            // Connects the instruction that left the region to the code recorded now.
            steps = record(region, region == left ? region.instructions.get(state.exitAddress) : null, maxSteps);
        } else if (region == left) {
            // The jump that left the region was not recorded yet.
            link(region, region.instructions.get(state.exitAddress), region.instructions.get(head.pc));
        }
        Recorded entry = region.instructions.get(head.pc);
        if (entry == null || region.invalid) {
            head.invalidations++; // cannot be compiled, or not worth it
            return steps;
        }
        if (region.entries.add(entry)) {
            region.changed = true;
        }
        head.region = region;
        return steps;
    }

    private static void link(Region region, Recorded from, Recorded to) {
        if (from != null && !from.successors.contains(to)) {
            from.successors.add(to);
            region.changed = true;
        }
    }

    /** Interprets from the current pc and adds what runs to a region. */
    private long record(Region region, Recorded previous, long maxSteps) {
        long generation = memory.codeGeneration();
        long steps = 0;
        long limit = Math.min(maxSteps, MAX_RECORDED_STEPS);
        while (steps < limit && !cpu.halted()) {
            long at = cpu.pc() & pcMask;
            Recorded current = region.instructions.get(at);
            if (current == null) {
                RegionInstruction instruction = region.instructions.size() >= MAX_INSTRUCTIONS
                        || memory.codeVersion(at) < 0 ? null : cpu.decodeForRegion(at);
                if (instruction == null) {
                    break;
                }
                current = new Recorded(instruction);
                region.instructions.put(at, current);
                owners.putIfAbsent(at, region);
                addPage(region, at);
                addPage(region, instruction.next - 1);
                region.changed = true;
            }
            link(region, previous, current);
            cpu.step();
            steps++;
            if (memory.codeGeneration() != generation) {
                if (!isValid(region)) {
                    break;
                }
                generation = memory.codeGeneration();
            }
            if ((current.instruction.traits & RegionInstruction.BRANCH) == 0
                    && (cpu.pc() & pcMask) != current.instruction.next) {
                throw new IllegalStateException("unexpected jump at 0x" + Long.toHexString(at));
            }
            previous = current;
        }
        return steps;
    }

    private void addPage(Region region, long address) {
        region.pageVersions.putIfAbsent(address & ~Memory.PAGE_MASK, memory.codeVersion(address));
    }
}
