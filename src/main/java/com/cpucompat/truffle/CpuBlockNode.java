package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.ExplodeLoop;

/** Executes a fixed batch of guest instructions inside the Truffle AST. */
final class CpuBlockNode extends Node {
    private static final int BLOCK_SIZE = 8;

    @ExplodeLoop
    long executeFixed(AbstractCpu cpu) {
        for (int i = 0; i < BLOCK_SIZE; i++) {
            if (cpu.halted()) return i;
            cpu.step();
        }
        return BLOCK_SIZE;
    }

    @ExplodeLoop
    long execute(AbstractCpu cpu, long remaining) {
        int count = (int) Math.min(BLOCK_SIZE, remaining);
        for (int i = 0; i < count; i++) {
            if (cpu.halted()) return i;
            cpu.step();
        }
        return count;
    }
}
