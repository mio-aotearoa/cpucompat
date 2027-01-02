/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu;

/** An immutable decoded guest instruction that can be compiled as a constant. */
public class RegionInstruction {
    /** May set pc to something other than {@link #next}. */
    public static final int BRANCH = 1;
    /** May write guest memory, and with it the code being executed. */
    public static final int STORE = 2;

    public final long address;
    public final long next;
    public final int traits;

    public RegionInstruction(long address, long next, int traits) {
        this.address = address;
        this.next = next;
        this.traits = traits;
    }

    /** An instruction that is fully described by one 32-bit word. */
    public static final class Word extends RegionInstruction {
        public final long word;

        public Word(long address, long next, int traits, long word) {
            super(address, next, traits);
            this.word = word;
        }
    }
}
