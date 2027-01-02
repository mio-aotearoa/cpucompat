/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

/** Executes hot guest code starting at the current program counter of a CPU. */
public interface RegionRunner {
    /**
     * Called after a backward jump. Executes at most {@code maxSteps} instructions and
     * returns how many; zero means that the caller should interpret the next one.
     */
    long run(long maxSteps);
}
