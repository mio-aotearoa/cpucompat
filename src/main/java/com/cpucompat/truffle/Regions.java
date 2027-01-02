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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds hot guest code and runs it as Truffle call targets.
 *
 * <p>When the target of a backward jump becomes hot, the program is recorded for a while as
 * it is interpreted. The recorded instructions and the jumps between them form a control
 * flow graph, which is divided into regions so that the most frequent jumps stay inside
 * one region. {@link RegionRootNode} executes a region and Truffle compiles it in the
 * background. The normal interpreter keeps running until the compiled code is ready. A
 * region is left when execution takes a path that is not part of it.
 */
final class Regions implements RegionRunner {
    /** Small regions are compiled in parallel, and larger ones take disproportionately long. */
    private static final int MAX_REGION_SIZE = 100;
    /** Pieces up to this size may make a region up to twice as large as the maximum. */
    private static final int SMALL_REGION_SIZE = 15;
    private static final int MAX_RECORDED_STEPS = 500_000;
    private static final int MAX_RECORDED_INSTRUCTIONS = 8000;
    /** Code that ran less often while recording is not worth compiling. */
    private static final int MIN_EXECUTIONS = 4;
    private static final int MAX_VERSIONS = 8;
    private static final int MAX_INVALIDATIONS = 4;
    private static final int TABLE_SIZE = 4096;
    /** Visits between two checks whether a new version is compiled. */
    private static final int POLL_INTERVAL = 8;
    /** Bounds the time between two safepoint polls. */
    private static final long MAX_STEPS_PER_CALL = 500_000_000;

    /** State of one address that is the target of a backward jump or of a region exit. */
    private static final class Head {
        final long pc;
        int count;
        int failures;

        /** The region that contains the address. */
        Region region;
        /** The installed version of the region, if the address is one of its entries. */
        Version installed;

        Head(long pc) {
            this.pc = pc;
        }
    }

    /** One recorded instruction and how often each other instruction followed it. */
    static final class Recorded {
        final RegionInstruction instruction;
        final List<Edge> edges = new ArrayList<>(2);
        Region region;
        long executions;
        /** Used by {@link RegionRootNode} while it links a region. */
        int index;

        Recorded(RegionInstruction instruction) {
            this.instruction = instruction;
        }

        Edge edgeTo(Recorded target) {
            for (Edge edge : edges) {
                if (edge.target == target) {
                    return edge;
                }
            }
            Edge edge = new Edge(this, target);
            edges.add(edge);
            return edge;
        }
    }

    static final class Edge {
        final Recorded source;
        final Recorded target;
        long count;

        Edge(Recorded source, Recorded target) {
            this.source = source;
            this.target = target;
        }
    }

    /** One compiled form of a region. */
    private static final class Version {
        final CallTarget target;
        final Set<Long> entries = new LinkedHashSet<>();

        Version(CallTarget target) {
            this.target = target;
        }
    }

    static final class Region {
        final List<Recorded> instructions = new ArrayList<>();
        final Set<Recorded> entries = new LinkedHashSet<>();
        /** Code versions of all pages that hold instructions of the region. */
        private final Map<Long, Long> pageVersions = new HashMap<>();
        private long generation;
        private boolean invalid;
        private int versions;
        private int visits;
        private Version installed;
        private Version pending;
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
    /** All instructions that belong to a valid region, by address. */
    private final Map<Long, Recorded> instructions = new HashMap<>();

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
            if (region == null || region.generation != memory.codeGeneration() && !isValid(region)) {
                region = findRegion(head);
                if (region == null) {
                    if (head.failures > MAX_INVALIDATIONS || ++head.count < threshold) {
                        return steps;
                    }
                    head.count = 0;
                    return steps + record(head, maxSteps - steps);
                }
            }
            Version version = head.installed;
            if (version == null || version != region.installed || region.pending != null) {
                version = select(head, region, left);
            }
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

    private Region findRegion(Head head) {
        if (head.region != null) { // the code was changed
            head.failures++;
            head.count = 0;
        }
        Recorded recorded = instructions.get(head.pc);
        head.installed = null;
        head.region = recorded != null && isValid(recorded.region) ? recorded.region : null;
        return head.region;
    }

    /** Returns the version to call for an entry, or null to continue in the interpreter. */
    private Version select(Head head, Region region, Region left) {
        Version pending = region.pending;
        if (pending != null && pending.entries.contains(head.pc)
                && (interpretRegions || region.visits++ % POLL_INTERVAL == 0)) {
            return pending;
        }
        Version installed = region.installed;
        head.installed = installed != null && installed.entries.contains(head.pc) ? installed : null;
        if (head.installed == null && installed != null && pending == null && region.versions < MAX_VERSIONS
                && ++head.count >= (long) threshold * 10 << region.versions) {
            // Execution often continues here, but the region cannot be entered here.
            head.count = 0;
            Recorded target = instructions.get(head.pc);
            Recorded source = region == left ? instructions.get(state.exitAddress) : null;
            if (source != null && source.edges.stream().noneMatch(edge -> edge.target == target)) {
                source.edgeTo(target).count = source.executions;
            } else {
                region.entries.add(target);
            }
            compile(region);
        }
        return head.installed;
    }

    private void compile(Region region) {
        region.versions++;
        region.visits = 0;
        Version version = new Version(new RegionRootNode(language, cpu, memory, state, region,
                interpretRegions).getCallTarget());
        for (Recorded entry : region.entries) {
            version.entries.add(entry.instruction.address);
        }
        region.pending = version;
        // Calls that only make the runtime submit the target for compilation.
        state.submit = true;
        version.target.call();
        version.target.call();
        state.submit = false;
    }

    private boolean isValid(Region region) {
        long generation = memory.codeGeneration();
        if (region.generation != generation && !region.invalid) {
            for (Map.Entry<Long, Long> page : region.pageVersions.entrySet()) {
                if (memory.codeVersion(page.getKey()) != page.getValue()) {
                    region.invalid = true;
                    for (Recorded recorded : region.instructions) {
                        instructions.remove(recorded.instruction.address);
                    }
                    return false;
                }
            }
            region.generation = generation;
        }
        return !region.invalid;
    }

    /**
     * Interprets from the current pc, makes regions of the code that ran, and returns how
     * many instructions were executed.
     */
    private long record(Head head, long maxSteps) {
        long generation = memory.codeGeneration();
        long limit = Math.min(maxSteps, MAX_RECORDED_STEPS);
        Map<Long, Recorded> added = new LinkedHashMap<>();
        Recorded previous = null;
        long steps = 0;
        boolean complete = false; // reached code that already belongs to a region
        while (steps < limit && !cpu.halted()) {
            long at = cpu.pc() & pcMask;
            Recorded current = null;
            if (previous != null && !previous.edges.isEmpty()
                    && previous.edges.get(0).target.instruction.address == at) {
                current = previous.edges.get(0).target;
            }
            if (current == null) {
                current = added.get(at);
            }
            boolean inRegion = current == null && instructions.containsKey(at);
            if (inRegion) {
                complete = true;
                break;
            }
            if (current == null && added.size() < MAX_RECORDED_INSTRUCTIONS && memory.codeVersion(at) >= 0) {
                RegionInstruction instruction = cpu.decodeForRegion(at);
                if (instruction != null) {
                    current = new Recorded(instruction);
                    added.put(at, current);
                }
            }
            cpu.step();
            steps++;
            if (memory.codeGeneration() != generation) {
                head.failures++;
                return steps; // the recorded code may have changed
            }
            if (current != null) {
                current.executions++;
                if (previous != null) {
                    previous.edgeTo(current).count++;
                }
                if ((current.instruction.traits & RegionInstruction.BRANCH) == 0
                        && (cpu.pc() & pcMask) != current.instruction.next) {
                    throw new IllegalStateException("unexpected jump at 0x" + Long.toHexString(at));
                }
            }
            previous = current;
        }
        makeRegions(added, complete && steps < MAX_RECORDED_STEPS / 10 ? 1 : MIN_EXECUTIONS);
        if (!instructions.containsKey(head.pc)) {
            head.failures++; // cannot be compiled, or not worth it
        }
        return steps;
    }

    /** Divides recorded code into regions, starting with the most frequent jumps. */
    private void makeRegions(Map<Long, Recorded> added, int minExecutions) {
        List<Edge> edges = new ArrayList<>();
        for (Recorded recorded : added.values()) {
            recorded.region = new Region();
            recorded.region.instructions.add(recorded);
            edges.addAll(recorded.edges);
        }
        edges.sort(Comparator.comparingLong((Edge edge) -> edge.count).reversed());
        for (Edge edge : edges) {
            Region a = edge.source.region;
            Region b = edge.target.region;
            Region large = a.instructions.size() >= b.instructions.size() ? a : b;
            Region small = large == a ? b : a;
            // Small pieces may exceed the limit, because entering them would take longer than running them.
            int limit = small.instructions.size() <= SMALL_REGION_SIZE ? MAX_REGION_SIZE * 2 : MAX_REGION_SIZE;
            if (a != b && edge.count >= minExecutions && a.instructions.size() + b.instructions.size() <= limit) {
                for (Recorded recorded : small.instructions) {
                    recorded.region = large;
                }
                large.instructions.addAll(small.instructions);
            }
        }
        Map<Region, Long> regions = new LinkedHashMap<>(); // and how many instructions they executed
        for (Recorded recorded : added.values()) {
            regions.merge(recorded.region, recorded.executions, Long::sum);
        }
        regions.keySet().removeIf(region -> region.instructions.stream()
                .allMatch(recorded -> recorded.executions < minExecutions));
        for (Region region : regions.keySet()) {
            region.generation = memory.codeGeneration();
            for (Recorded recorded : region.instructions) {
                RegionInstruction instruction = recorded.instruction;
                instructions.put(instruction.address, recorded);
                addPage(region, instruction.address);
                addPage(region, instruction.next - 1);
                // The path that was not taken while recording often exists in the region.
                Recorded next = added.get(instruction.next);
                if (next != null && next.region == region) {
                    recorded.edgeTo(next);
                }
            }
        }
        for (Recorded recorded : added.values()) {
            for (Edge edge : recorded.edges) {
                // The interpreter switches to compiled code at backward jumps.
                boolean loop = edge.count >= minExecutions
                        && edge.target.instruction.address <= recorded.instruction.address;
                if ((loop || edge.target.region != recorded.region) && regions.containsKey(edge.target.region)) {
                    edge.target.region.entries.add(edge.target);
                }
            }
        }
        regions.entrySet().stream().sorted(Map.Entry.<Region, Long>comparingByValue().reversed())
                .map(Map.Entry::getKey).forEach(region -> {
                    if (region.entries.isEmpty()) {
                        region.entries.add(region.instructions.stream()
                                .max(Comparator.comparingLong(recorded -> recorded.executions)).get());
                    }
                    compile(region);
                });
    }

    private void addPage(Region region, long address) {
        region.pageVersions.putIfAbsent(address & ~Memory.PAGE_MASK, memory.codeVersion(address));
    }
}
