/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

import com.cpucompat.Arch;

/** Common interface of the user-mode instruction interpreters. */
public interface Cpu {
    Arch arch();

    /** Sets the entry program counter and initial stack pointer. */
    void init(long entry, long stackPointer);

    /** Executes one instruction. */
    void step();

    long pc();

    /** Returns a register for tests and tracing. The index is architecture specific. */
    long register(int index);

    boolean halted();

    int exitCode();
}
