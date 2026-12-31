/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.memory.Memory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Loader for the nonstandard flat 16-bit x86 image format.
 *
 * <p>There is no standard static ELF format for 16-bit real mode x86. The
 * image has a 16-byte header: ASCII {@code X16\0}, a 32-bit little-endian
 * entry address, a 32-bit load address, a 32-bit code size, and then the raw
 * 16-bit machine code. The code runs in flat (unsegmented) 16-bit addressing
 * with the stack at the top of the 64 KiB region.
 */
public final class RawImageLoader {
    private static final byte[] MAGIC = {'X', '1', '6', 0};
    public static final long MEMORY_TOP = 0x1_0000L;

    private RawImageLoader() {
    }

    public static boolean isX86_16(byte[] image) {
        if (image.length < 16) {
            return false;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (image[i] != MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    public static long loadX86_16(byte[] image, Memory memory) {
        if (!isX86_16(image)) {
            throw new ElfException("not an x86-16 image");
        }
        ByteBuffer buf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        long entry = Integer.toUnsignedLong(buf.getInt(4));
        long loadAddress = Integer.toUnsignedLong(buf.getInt(8));
        long size = Integer.toUnsignedLong(buf.getInt(12));
        if (size > image.length - 16 || loadAddress + size > MEMORY_TOP) {
            throw new ElfException("x86-16 image does not fit the 64 KiB address space");
        }
        if (entry >= MEMORY_TOP) {
            throw new ElfException("x86-16 entry is outside the 64 KiB address space");
        }
        memory.writeBytes(loadAddress, image, 16, (int) size);
        return entry;
    }
}
