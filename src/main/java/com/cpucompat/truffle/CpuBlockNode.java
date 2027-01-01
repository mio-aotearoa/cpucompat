package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.ExplodeLoop;

/** Executes a fixed batch of guest instructions inside the Truffle AST. */
final class CpuBlockNode extends Node {
    private static final int BLOCK_SIZE = 8;
    @Node.Children private final CpuInstructionNode[] instructions = createInstructions();

    private static CpuInstructionNode[] createInstructions() {
        CpuInstructionNode[] nodes = new CpuInstructionNode[BLOCK_SIZE];
        for (int i = 0; i < nodes.length; i++) nodes[i] = new CpuInstructionNode();
        return nodes;
    }

    @ExplodeLoop(kind = ExplodeLoop.LoopExplosionKind.MERGE_EXPLODE)
    long executeFixed(AbstractCpu cpu) {
        for (int i = 0; i < BLOCK_SIZE; i++) {
            if (CompilerDirectives.injectBranchProbability(CompilerDirectives.UNLIKELY_PROBABILITY,
                    cpu.halted())) return i;
            instructions[i].execute(cpu);
        }
        return BLOCK_SIZE;
    }

    @ExplodeLoop(kind = ExplodeLoop.LoopExplosionKind.MERGE_EXPLODE)
    long execute(AbstractCpu cpu, long remaining) {
        int count = (int) Math.min(BLOCK_SIZE, remaining);
        for (int i = 0; i < count; i++) {
            if (CompilerDirectives.injectBranchProbability(CompilerDirectives.UNLIKELY_PROBABILITY,
                    cpu.halted())) return i;
            instructions[i].execute(cpu);
        }
        return count;
    }

    private static final class CpuInstructionNode extends Node {
        void execute(AbstractCpu cpu) {
            cpu.step();
        }
    }
}
