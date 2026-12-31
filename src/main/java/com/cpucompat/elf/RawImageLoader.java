/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.memory.Memory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Loaders for the nonstandard flat x86-16, FDS and RDNA 4 image formats.
 *
 * <p>There is no standard static ELF format for 16-bit real mode x86 or a
 * user-mode AMD GPU program. Each image has a 16-byte header: a four-byte
 * ASCII magic, a 32-bit little-endian entry address, a 32-bit load address, a
 * 32-bit image size, and then the raw machine code. The x86-16 magic is
 * {@code X16\0}, FDS uses {@code FDS\0}, and RDNA 4 uses {@code RDNA}. The x86-16 code runs in
 * flat (unsegmented) 16-bit addressing with the stack at the top of the 64 KiB
 * region. RDNA 4 code and data are mapped at the load address in the normal
 * 64-bit guest memory space.
 */
public final class RawImageLoader {
    private static final byte[] MAGIC_X86_16 = {'X', '1', '6', 0};
    private static final byte[] MAGIC_RDNA4 = {'R', 'D', 'N', 'A'};
    private static final byte[] MAGIC_FDS = {'F', 'D', 'S', 0};
    public static final long MEMORY_TOP = 0x1_0000L;
    public static final long FDS_MEMORY_SIZE = 0x8000L;

    private RawImageLoader() {
    }

    public static boolean isX86_16(byte[] image) {
        return hasMagic(image, MAGIC_X86_16);
    }

    public static boolean isRdna4(byte[] image) {
        return hasMagic(image, MAGIC_RDNA4);
    }

    public static boolean isFds(byte[] image) {
        return hasMagic(image, MAGIC_FDS);
    }

    private static boolean hasMagic(byte[] image, byte[] magic) {
        if (image.length < 16) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if (image[i] != magic[i]) {
                return false;
            }
        }
        return true;
    }

    /** Result of loading a flat image. */
    public record RawImage(long entry, long loadAddress, long size) {
    }

    public static long loadX86_16(byte[] image, Memory memory) {
        RawImage loaded = loadRaw(image, memory, MAGIC_X86_16, "x86-16", MEMORY_TOP);
        return loaded.entry();
    }

    public static RawImage loadRdna4(byte[] image, Memory memory) {
        return loadRaw(image, memory, MAGIC_RDNA4, "RDNA 4", 1L << 32);
    }

    public static RawImage loadFds(byte[] image, Memory memory) {
        return loadRaw(image, memory, MAGIC_FDS, "FDS", FDS_MEMORY_SIZE);
    }

    private static RawImage loadRaw(byte[] image, Memory memory, byte[] magic, String name,
                                     long addressLimit) {
        if (!hasMagic(image, magic)) {
            throw new ElfException("not an " + name + " image");
        }
        ByteBuffer buf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        long entry = Integer.toUnsignedLong(buf.getInt(4));
        long loadAddress = Integer.toUnsignedLong(buf.getInt(8));
        long size = Integer.toUnsignedLong(buf.getInt(12));
        if (size > image.length - 16 || loadAddress + size > addressLimit) {
            throw new ElfException(name + " image does not fit the address space");
        }
        if (magic == MAGIC_FDS && ((entry | loadAddress | size) & 1) != 0) {
            throw new ElfException("FDS addresses and size must be word aligned");
        }
        if (entry >= (magic == MAGIC_FDS ? 0x2000L : addressLimit)) {
            throw new ElfException(name + " entry is outside the address space");
        }
        if (magic == MAGIC_X86_16) {
            // The x86-16 memory map is fixed at 64 KiB.
            memory.mapRegion(0, MEMORY_TOP);
        } else if (magic == MAGIC_FDS) {
            // FDS code and data are 16-bit words; map all 16K words so the
            // memory-mapped special registers are always present.
            memory.mapRegion(0, FDS_MEMORY_SIZE);
        } else {
            memory.mapRegion(loadAddress, Memory.alignUp(Math.max(1, size)));
        }
        memory.writeBytes(loadAddress, image, 16, (int) size);
        return new RawImage(entry, loadAddress, size);
    }
}
