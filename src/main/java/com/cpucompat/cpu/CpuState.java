/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

/**
 * Registers of a guest CPU. A region works on its own copy, which never escapes from the
 * compiled code, so the compiler keeps the program counter and flags in host registers and
 * removes flag computations that have no effect.
 */
public abstract class CpuState {
    public long pc;
    /** Instructions executed by the current region call. */
    public long steps;
}
