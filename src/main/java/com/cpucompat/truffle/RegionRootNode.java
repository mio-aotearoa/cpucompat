/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuState;
import com.cpucompat.cpu.RegionInstruction;
import com.cpucompat.memory.Memory;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.ExplodeLoop.LoopExplosionKind;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.RootNode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Executes a recorded region. All instructions are compilation constants, so partial
 * evaluation unrolls the loop into the recorded control flow graph and folds the decoding
 * of every instruction.
 */
final class RegionRootNode extends RootNode {
    /**
     * After this many instructions, a region returns when it reaches one of its entries, so
     * that its caller can switch to a better version.
     */
    private static final long FIRST_TIER_STEPS = 2_000_000;
    private static final long LAST_TIER_STEPS = 50_000_000;
    /** Reported for a region that waits for compilation; above all compilation thresholds. */
    private static final int HOT_LOOP_COUNT = 1_000_000;

    private static final class Step {
        final RegionInstruction instruction;
        final boolean branch;
        final boolean store;
        /** Index of the following instruction, or -1 to leave the region. Unused for branches. */
        @CompilationFinal int next = -1;
        @CompilationFinal(dimensions = 1) long[] targetAddresses;
        @CompilationFinal(dimensions = 1) int[] targets;
        @CompilationFinal(dimensions = 1) double[] probabilities;
        /** Position in its basic block, starting at 1. */
        @CompilationFinal int position;
        @CompilationFinal boolean endsBlock;
        @CompilationFinal boolean entry;

        Step(RegionInstruction instruction) {
            this.instruction = instruction;
            this.branch = (instruction.traits & RegionInstruction.BRANCH) != 0;
            this.store = (instruction.traits & RegionInstruction.STORE) != 0;
        }
    }

    private final AbstractCpu cpu;
    private final Memory memory;
    private final RegionState state;
    private final long pcMask;
    private final boolean interpret;
    @CompilationFinal(dimensions = 1) private final Step[] steps;
    @CompilationFinal(dimensions = 1) private final int[] entries;

    /** @param interpret also runs without being compiled */
    RegionRootNode(CpuLanguage language, AbstractCpu cpu, Memory memory, RegionState state,
                   Regions.Region region, boolean interpret) {
        super(language);
        this.cpu = cpu;
        this.memory = memory;
        this.state = state;
        this.pcMask = cpu.pcMask();
        this.interpret = interpret;
        this.steps = link(region);
        this.entries = region.entries.stream().mapToInt(entry -> entry.index).toArray();
    }

    /** Orders the instructions so that straight-line code is contiguous, and links them. */
    private static Step[] link(Regions.Region region) {
        List<Regions.Recorded> order = new ArrayList<>();
        Set<Regions.Recorded> seen = new HashSet<>();
        ArrayDeque<Regions.Recorded> pending = new ArrayDeque<>(region.entries);
        while (!pending.isEmpty()) {
            Regions.Recorded recorded = pending.pop();
            if (!seen.add(recorded)) {
                continue;
            }
            recorded.index = order.size();
            order.add(recorded);
            List<Regions.Edge> edges = edgesInside(region, recorded);
            for (int i = edges.size() - 1; i >= 0; i--) { // continue with the most frequent one
                pending.push(edges.get(i).target);
            }
        }
        int[] predecessors = new int[order.size()];
        for (Regions.Recorded recorded : order) {
            for (Regions.Edge edge : edgesInside(region, recorded)) {
                predecessors[edge.target.index]++;
            }
        }
        Step[] steps = new Step[order.size()];
        for (int i = 0; i < steps.length; i++) {
            steps[i] = new Step(order.get(i).instruction);
        }
        for (Regions.Recorded entry : region.entries) {
            steps[entry.index].entry = true;
        }
        boolean[] continues = new boolean[steps.length]; // continues the block of its predecessor
        for (int i = 0; i < steps.length; i++) {
            List<Regions.Edge> edges = edgesInside(region, order.get(i));
            Step step = steps[i];
            step.targets = new int[edges.size()];
            step.targetAddresses = new long[edges.size()];
            step.probabilities = new double[edges.size()];
            double remaining = Math.max(1, order.get(i).executions);
            for (int k = 0; k < edges.size(); k++) {
                Regions.Edge edge = edges.get(k);
                step.targets[k] = edge.target.index;
                step.targetAddresses[k] = edge.target.instruction.address;
                // Probability of this target if none of the previous ones is taken.
                step.probabilities[k] = Math.clamp(edge.count / Math.max(1, remaining), 0.001, 0.999);
                remaining -= edge.count;
            }
            step.endsBlock = true;
            if (!step.branch && step.targets.length == 1) {
                int next = step.targets[0];
                step.next = next;
                if (!steps[next].entry && predecessors[next] == 1) {
                    step.endsBlock = false;
                    continues[next] = true;
                }
            }
        }
        for (int i = 0; i < steps.length; i++) {
            if (!continues[i]) {
                int position = 1;
                for (int k = i; ; k = steps[k].next) {
                    steps[k].position = position++;
                    if (steps[k].endsBlock) {
                        break;
                    }
                }
            }
        }
        return steps;
    }

    /** The jumps of an instruction that stay in the region, most frequent first. */
    private static List<Regions.Edge> edgesInside(Regions.Region region, Regions.Recorded recorded) {
        return recorded.edges.stream().filter(edge -> edge.target.region == region)
                .sorted(Comparator.comparingLong((Regions.Edge edge) -> edge.count).reversed()).toList();
    }

    @Override
    public Object execute(VirtualFrame frame) {
        if (CompilerDirectives.inInterpreter() && !interpret) {
            LoopNode.reportLoopCount(this, HOT_LOOP_COUNT);
            return 0;
        }
        if (state.submit) {
            return 0;
        }
        state.executed = true;
        CpuState registers = cpu.enterRegion();
        try {
            long entrySteps = CompilerDirectives.hasNextTier() ? FIRST_TIER_STEPS : LAST_TIER_STEPS;
            run(registers, Math.min(entrySteps, state.limit));
        } finally {
            cpu.leaveRegion(registers);
            state.steps = registers.steps;
        }
        if (CompilerDirectives.hasNextTier()) {
            LoopNode.reportLoopCount(this, (int) Math.min(state.steps >>> 4, HOT_LOOP_COUNT));
        }
        return 0;
    }

    /** True if the region has to return before it continues at a step. */
    private boolean mustReturn(CpuState registers, Step from, int index, int target, long softLimit) {
        boolean entry = steps[target].entry;
        if ((entry || target <= index) && CompilerDirectives.injectBranchProbability(
                CompilerDirectives.SLOWPATH_PROBABILITY, registers.steps >= softLimit)
                && (entry || registers.steps >= state.limit)) {
            state.exitAddress = from.instruction.address;
            return true;
        }
        return false;
    }

    @ExplodeLoop(kind = LoopExplosionKind.MERGE_EXPLODE)
    private void run(CpuState registers, long softLimit) {
        int index = -1;
        next: while (true) {
            CompilerAsserts.partialEvaluationConstant(index);
            if (index < 0) {
                long entry = state.entry;
                for (int i = 0; i < entries.length; i++) {
                    if (entry == steps[entries[i]].instruction.address) {
                        index = entries[i];
                        continue next;
                    }
                }
                throw CompilerDirectives.shouldNotReachHere();
            }
            Step step = steps[index];
            cpu.executeInRegion(registers, step.instruction);
            if (step.store && CompilerDirectives.injectBranchProbability(
                    CompilerDirectives.SLOWPATH_PROBABILITY, memory.codeGeneration() != state.generation)) {
                registers.steps += step.position;
                state.exitAddress = step.instruction.address;
                return;
            }
            if (step.branch) {
                registers.steps += step.position;
                long pc = registers.pc & pcMask;
                for (int i = 0; i < step.targets.length; i++) {
                    if (CompilerDirectives.injectBranchProbability(step.probabilities[i],
                            pc == step.targetAddresses[i])) {
                        int target = step.targets[i];
                        if (mustReturn(registers, step, index, target, softLimit)) {
                            return;
                        }
                        index = target;
                        continue next;
                    }
                }
                state.exitAddress = step.instruction.address;
                return;
            }
            if (step.endsBlock) {
                registers.steps += step.position;
                if (step.next < 0) {
                    state.exitAddress = step.instruction.address;
                    return;
                }
                if (mustReturn(registers, step, index, step.next, softLimit)) {
                    return;
                }
            }
            index = step.next;
        }
    }

    @Override
    public String getName() {
        return "region@" + Long.toHexString(steps[entries[0]].instruction.address);
    }

    @Override
    public String toString() {
        return getName() + "[" + steps.length + "]";
    }
}
