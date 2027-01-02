/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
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
import java.util.Collection;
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
                   Collection<Regions.Recorded> entries, boolean interpret) {
        super(language);
        this.cpu = cpu;
        this.memory = memory;
        this.state = state;
        this.pcMask = cpu.pcMask();
        this.interpret = interpret;
        this.steps = link(entries);
        this.entries = entries.stream().mapToInt(entry -> entry.index).toArray();
    }

    /** Orders the instructions so that straight-line code is contiguous, and links them. */
    private static Step[] link(Collection<Regions.Recorded> entries) {
        List<Regions.Recorded> order = new ArrayList<>();
        Set<Regions.Recorded> seen = new HashSet<>();
        ArrayDeque<Regions.Recorded> pending = new ArrayDeque<>(entries);
        while (!pending.isEmpty()) {
            Regions.Recorded recorded = pending.pop();
            if (!seen.add(recorded)) {
                continue;
            }
            recorded.index = order.size();
            order.add(recorded);
            for (int i = recorded.successors.size() - 1; i >= 0; i--) {
                pending.push(recorded.successors.get(i));
            }
        }
        int[] predecessors = new int[order.size()];
        for (Regions.Recorded recorded : order) {
            for (Regions.Recorded successor : recorded.successors) {
                predecessors[successor.index]++;
            }
        }
        Step[] steps = new Step[order.size()];
        for (int i = 0; i < steps.length; i++) {
            steps[i] = new Step(order.get(i).instruction);
        }
        for (Regions.Recorded entry : entries) {
            steps[entry.index].entry = true;
        }
        boolean[] continues = new boolean[steps.length]; // continues the block of its predecessor
        for (int i = 0; i < steps.length; i++) {
            List<Regions.Recorded> successors = order.get(i).successors;
            Step step = steps[i];
            step.targets = new int[successors.size()];
            step.targetAddresses = new long[successors.size()];
            for (int k = 0; k < successors.size(); k++) {
                step.targets[k] = successors.get(k).index;
                step.targetAddresses[k] = successors.get(k).instruction.address;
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

    @Override
    public Object execute(VirtualFrame frame) {
        if (CompilerDirectives.inInterpreter() && !interpret) {
            LoopNode.reportLoopCount(this, HOT_LOOP_COUNT);
            return 0;
        }
        state.executed = true;
        run(CompilerDirectives.hasNextTier() ? FIRST_TIER_STEPS : LAST_TIER_STEPS);
        if (CompilerDirectives.hasNextTier()) {
            LoopNode.reportLoopCount(this, (int) Math.min(state.steps >>> 4, HOT_LOOP_COUNT));
        }
        return 0;
    }

    /** True if the region has to return before it continues at a step. */
    private boolean mustReturn(Step from, int index, int target, long entrySteps) {
        if (state.steps >= entrySteps && steps[target].entry || target <= index && state.steps >= state.limit) {
            state.exitAddress = from.instruction.address;
            return true;
        }
        return false;
    }

    @ExplodeLoop(kind = LoopExplosionKind.MERGE_EXPLODE)
    private void run(long entrySteps) {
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
            cpu.executeInRegion(step.instruction);
            if (step.store && memory.codeGeneration() != state.generation) {
                state.steps += step.position;
                state.exitAddress = step.instruction.address;
                return;
            }
            if (step.branch) {
                state.steps += step.position;
                long pc = cpu.pc() & pcMask;
                for (int i = 0; i < step.targets.length; i++) {
                    if (pc == step.targetAddresses[i]) {
                        int target = step.targets[i];
                        if (mustReturn(step, index, target, entrySteps)) {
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
                state.steps += step.position;
                if (step.next < 0) {
                    state.exitAddress = step.instruction.address;
                    return;
                }
                if (mustReturn(step, index, step.next, entrySteps)) {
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
