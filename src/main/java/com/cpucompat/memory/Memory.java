/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import java.util.HashMap;
import java.util.Map;

/**
 * Sparse little-endian guest memory. Pages are 4 KiB and allocated on demand.
 * An access to a page that was never mapped raises {@link MemoryFault}.
 */
public final class Memory {
    public static final int PAGE_SHIFT = 12;
    public static final int PAGE_SIZE = 1 << PAGE_SHIFT;
    public static final long PAGE_MASK = PAGE_SIZE - 1;

    private final Map<Long, byte[]> pages = new HashMap<>();
    private final Map<Long, Long> executablePageVersions = new HashMap<>();
    private static final int PAGE_CACHE_SIZE = 1024;
    private final long[] cachedPageNumbers = new long[PAGE_CACHE_SIZE];
    private final byte[][] cachedPages = new byte[PAGE_CACHE_SIZE][];
    private long hotPageNumber = Long.MIN_VALUE;
    private byte[] hotPage;
    private long hotExecutablePageNumber = Long.MIN_VALUE;
    private long hotExecutableVersion;
    private long hotNonExecutableWritePage = Long.MIN_VALUE;
    private static final int NON_EXEC_CACHE_SIZE = 64;
    private final long[] nonExecutableWritePages = new long[NON_EXEC_CACHE_SIZE];

    public Memory() {
        java.util.Arrays.fill(cachedPageNumbers, Long.MIN_VALUE);
        java.util.Arrays.fill(nonExecutableWritePages, Long.MIN_VALUE);
    }

    public static long alignDown(long value) {
        return value & ~PAGE_MASK;
    }

    public static long alignUp(long value) {
        return (value + PAGE_MASK) & ~PAGE_MASK;
    }

    public void mapRegion(long start, long size) {
        if (size <= 0) {
            return;
        }
        long first = start >>> PAGE_SHIFT;
        long last = (start + size - 1) >>> PAGE_SHIFT;
        if (Long.compareUnsigned(last, first) < 0) {
            throw new IllegalArgumentException("region wraps address space");
        }
        for (long page = first; ; page++) {
            pages.computeIfAbsent(page, k -> new byte[PAGE_SIZE]);
            if (page == last) {
                break;
            }
        }
    }

    public boolean isMapped(long address) {
        return pages.containsKey(address >>> PAGE_SHIFT);
    }

    public void markExecutable(long start, long size) {
        if (size <= 0) return;
        long first = start >>> PAGE_SHIFT;
        long last = (start + size - 1) >>> PAGE_SHIFT;
        for (long page = first; ; page++) {
            executablePageVersions.putIfAbsent(page, 0L);
            nonExecutableWritePages[(int) page & (NON_EXEC_CACHE_SIZE - 1)] = Long.MIN_VALUE;
            if (page == hotNonExecutableWritePage) {
                hotNonExecutableWritePage = Long.MIN_VALUE;
            }
            if (page == last) break;
        }
    }

    public long codeVersion(long address) {
        long page = address >>> PAGE_SHIFT;
        if (page == hotExecutablePageNumber) {
            return hotExecutableVersion;
        }
        flushHotExecutableVersion();
        Long version = executablePageVersions.get(page);
        if (version == null) {
            return -1L;
        }
        hotExecutablePageNumber = page;
        hotExecutableVersion = version;
        return version;
    }

    private byte[] page(long address, boolean write, int size) {
        long pageNumber = address >>> PAGE_SHIFT;
        if (pageNumber == hotPageNumber) {
            return hotPage;
        }
        int slot = (int) pageNumber & (PAGE_CACHE_SIZE - 1);
        byte[] page = cachedPageNumbers[slot] == pageNumber ? cachedPages[slot] : null;
        if (page == null) {
            page = pages.get(pageNumber);
            if (page != null) {
                cachedPageNumbers[slot] = pageNumber;
                cachedPages[slot] = page;
            }
        }
        if (page == null) {
            throw new MemoryFault(address, write, size);
        }
        hotPageNumber = pageNumber;
        hotPage = page;
        return page;
    }

    public int read8(long address) {
        byte[] p = page(address, false, 1);
        return p[(int) (address & PAGE_MASK)] & 0xFF;
    }

    public int read16(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = page(address, false, 2);
            int offset = (int) (address & PAGE_MASK);
            return (p[offset] & 0xFF) | ((p[offset + 1] & 0xFF) << 8);
        }
        return read8(address) | (read8(address + 1) << 8);
    }

    public long read32(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, false, 4);
            int offset = (int) (address & PAGE_MASK);
            return (p[offset] & 0xFFL)
                    | ((p[offset + 1] & 0xFFL) << 8)
                    | ((p[offset + 2] & 0xFFL) << 16)
                    | ((p[offset + 3] & 0xFFL) << 24);
        }
        return (read8(address)
                | (read8(address + 1) << 8)
                | (read8(address + 2) << 16)
                | ((long) read8(address + 3) << 24)) & 0xFFFF_FFFFL;
    }

    public long read64(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = page(address, false, 8);
            int offset = (int) (address & PAGE_MASK);
            return (p[offset] & 0xFFL)
                    | ((p[offset + 1] & 0xFFL) << 8)
                    | ((p[offset + 2] & 0xFFL) << 16)
                    | ((p[offset + 3] & 0xFFL) << 24)
                    | ((p[offset + 4] & 0xFFL) << 32)
                    | ((p[offset + 5] & 0xFFL) << 40)
                    | ((p[offset + 6] & 0xFFL) << 48)
                    | ((p[offset + 7] & 0xFFL) << 56);
        }
        return read32(address) | (read32(address + 4) << 32);
    }

    public void write8(long address, int value) {
        byte[] p = page(address, true, 1);
        p[(int) (address & PAGE_MASK)] = (byte) value;
        bumpCodeVersion(address);
    }

    public void write16(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = page(address, true, 2);
            int offset = (int) (address & PAGE_MASK);
            p[offset] = (byte) value;
            p[offset + 1] = (byte) (value >>> 8);
            bumpCodeVersion(address);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
    }

    public void write32(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, true, 4);
            int offset = (int) (address & PAGE_MASK);
            p[offset] = (byte) value;
            p[offset + 1] = (byte) (value >>> 8);
            p[offset + 2] = (byte) (value >>> 16);
            p[offset + 3] = (byte) (value >>> 24);
            bumpCodeVersion(address);
            return;
        }
        write8(address, (int) value);
        write8(address + 1, (int) (value >>> 8));
        write8(address + 2, (int) (value >>> 16));
        write8(address + 3, (int) (value >>> 24));
    }

    public void write64(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = page(address, true, 8);
            int offset = (int) (address & PAGE_MASK);
            p[offset] = (byte) value;
            p[offset + 1] = (byte) (value >>> 8);
            p[offset + 2] = (byte) (value >>> 16);
            p[offset + 3] = (byte) (value >>> 24);
            p[offset + 4] = (byte) (value >>> 32);
            p[offset + 5] = (byte) (value >>> 40);
            p[offset + 6] = (byte) (value >>> 48);
            p[offset + 7] = (byte) (value >>> 56);
            bumpCodeVersion(address);
            return;
        }
        write32(address, value);
        write32(address + 4, value >>> 32);
    }

    public int read16BE(long address) {
        return (read8(address) << 8) | read8(address + 1);
    }

    public long read32BE(long address) {
        return ((long) read8(address) << 24)
                | (read8(address + 1) << 16)
                | (read8(address + 2) << 8)
                | read8(address + 3);
    }

    public long read64BE(long address) {
        return (read32BE(address) << 32) | read32BE(address + 4);
    }

    public void write16BE(long address, int value) {
        write8(address, value >>> 8);
        write8(address + 1, value);
    }

    public void write32BE(long address, long value) {
        write8(address, (int) (value >>> 24));
        write8(address + 1, (int) (value >>> 16));
        write8(address + 2, (int) (value >>> 8));
        write8(address + 3, (int) value);
    }

    public void write64BE(long address, long value) {
        write32BE(address, value >>> 32);
        write32BE(address + 4, value);
    }

    public byte[] readBytes(long address, int length) {
        byte[] result = new byte[length];
        readBytes(address, result, 0, length);
        return result;
    }

    public void readBytes(long address, byte[] destination, int offset, int length) {
        int done = 0;
        while (done < length) {
            long current = address + done;
            byte[] p = page(current, false, length);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = Math.min(length - done, PAGE_SIZE - inPage);
            System.arraycopy(p, inPage, destination, offset + done, chunk);
            done += chunk;
        }
    }

    public void writeBytes(long address, byte[] source, int offset, int length) {
        int done = 0;
        while (done < length) {
            long current = address + done;
            byte[] p = page(current, true, length);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = Math.min(length - done, PAGE_SIZE - inPage);
            System.arraycopy(source, offset + done, p, inPage, chunk);
            bumpCodeVersion(current);
            done += chunk;
        }
    }

    private void bumpCodeVersion(long address) {
        long page = address >>> PAGE_SHIFT;
        if (page == hotExecutablePageNumber) {
            hotExecutableVersion++;
            return;
        }
        if (page == hotNonExecutableWritePage) {
            return;
        }
        int execSlot = (int) page & (NON_EXEC_CACHE_SIZE - 1);
        if (nonExecutableWritePages[execSlot] == page) {
            hotNonExecutableWritePage = page;
            return;
        }
        Long version = executablePageVersions.get(page);
        if (version != null) {
            flushHotExecutableVersion();
            hotExecutablePageNumber = page;
            hotExecutableVersion = version + 1;
            executablePageVersions.put(page, hotExecutableVersion);
            hotNonExecutableWritePage = Long.MIN_VALUE;
        } else {
            nonExecutableWritePages[execSlot] = page;
            hotNonExecutableWritePage = page;
        }
    }

    private void flushHotExecutableVersion() {
        if (hotExecutablePageNumber != Long.MIN_VALUE) {
            executablePageVersions.put(hotExecutablePageNumber, hotExecutableVersion);
        }
    }

    public void writeBytes(long address, byte[] source) {
        writeBytes(address, source, 0, source.length);
    }
}
