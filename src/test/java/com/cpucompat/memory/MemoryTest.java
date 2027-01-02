/* This Source Code Form is subject to the terms of the Mozilla Public
* License, v. 2.0. If a copy of the MPL was not distributed with this
* file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

class MemoryTest {
    private static final int PAGE = Memory.PAGE_SIZE;
    private static final long IMAGE = 0x10000;
    private static final long MAPPINGS = 0x4000_0000L;
    private static final long STACK = 0x7fff_0000L;

    private static long attempt(LongSupplier access) {
        try {
            return access.getAsLong();
        } catch (MemoryFault fault) {
            return 0xfa017L;
        }
    }

    private static long access(Memory memory, int kind, long address, long value) {
        return attempt(() -> {
            switch (kind) {
                case 0: return memory.read8(address);
                case 1: return memory.read16(address);
                case 2: return memory.read32(address);
                case 3: return memory.read64(address);
                case 4: memory.write8(address, (int) value); return 0;
                case 5: memory.write16(address, (int) value); return 0;
                case 6: memory.write32(address, value); return 0;
                default: memory.write64(address, value); return 0;
            }
        });
    }

    /** Windows must only change the speed: gaps, page borders and code pages behave the same. */
    @Test
    void windowsDoNotChangeResults() {
        for (boolean trusted : new boolean[] {false, true}) {
        for (int seed = 0; seed < 20; seed++) {
            Random random = new Random(seed);
            Memory plain = Memory.create(trusted);
            Memory fast = Memory.create(trusted);
            long[] bases = {IMAGE, MAPPINGS, STACK};
            for (int step = 0; step < 20_000; step++) {
                // Add the windows while pages are in use, so that existing pages move.
                if (step == 2_000) fast.optimizeImage(IMAGE, IMAGE + 3 * PAGE, 3 * PAGE);
                if (step == 4_000) fast.optimizeStack(STACK, STACK + 6 * PAGE);
                if (step == 6_000) fast.optimizeMappings(MAPPINGS, MAPPINGS + 6 * PAGE);
                // Eight pages from one page before the window to one page after it.
                long page = bases[random.nextInt(3)] + (random.nextInt(8) - 1) * (long) PAGE;
                int action = random.nextInt(1_000);
                if (action < 2) {
                    plain.mapRegion(page, PAGE);
                    fast.mapRegion(page, PAGE);
                } else if (action == 2 && random.nextInt(4) == 0) {
                    plain.markExecutable(page, PAGE);
                    fast.markExecutable(page, PAGE);
                } else {
                    int offset = random.nextBoolean() ? random.nextInt(PAGE) : PAGE - 1 - random.nextInt(8);
                    int kind = random.nextInt(8);
                    long value = random.nextLong();
                    assertEquals(access(plain, kind, page + offset, value),
                            access(fast, kind, page + offset, value), "seed " + seed + " step " + step);
                    assertEquals(plain.codeVersion(page), fast.codeVersion(page));
                    assertEquals(plain.codeGeneration(), fast.codeGeneration());
                }
            }
            plain.close();
            fast.close();
        }
        }
    }

    @Test
    void writesToCodeInWindowChangeTheCodeVersion() {
        Memory memory = Memory.create();
        memory.mapRegion(IMAGE, 2 * PAGE);
        memory.optimizeImage(IMAGE, IMAGE + 2 * PAGE, 0);
        memory.write32(IMAGE, 1);
        memory.markExecutable(IMAGE, PAGE);
        long version = memory.codeVersion(IMAGE);
        memory.write32(IMAGE, 2);
        assertTrue(memory.codeVersion(IMAGE) > version);
        assertEquals(2, memory.read32(IMAGE));
    }

    @Test
    void reservedButUnmappedPagesFault() {
        Memory memory = Memory.create();
        memory.mapRegion(IMAGE, PAGE);
        memory.optimizeImage(IMAGE, IMAGE + PAGE, 4 * PAGE);
        assertThrows(MemoryFault.class, () -> memory.read8(IMAGE + PAGE));
        assertThrows(MemoryFault.class, () -> memory.write64(IMAGE + PAGE - 4, 1));
        memory.mapRegion(IMAGE + PAGE, PAGE);
        assertEquals(0, memory.read8(IMAGE + PAGE));
    }
}
