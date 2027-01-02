/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

/** Arguments and results of a region call, shared by {@link Regions} and its regions. */
final class RegionState {
    /** Address to start at, one of the entries of the region. */
    long entry;
    /** The region returns at the next backward jump when this many instructions were executed. */
    long limit;
    /** Code generation at the start of the call. */
    long generation;

    /** Makes the region return at once. */
    boolean submit;

    /** False if the region was not compiled and did nothing. */
    boolean executed;
    /** Instructions executed by the call. */
    long steps;
    /** Address of the last instruction executed by the call. */
    long exitAddress;
}
