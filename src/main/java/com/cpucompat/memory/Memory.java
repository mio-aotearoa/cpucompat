/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.memory.ByteArraySupport;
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
    private static final ByteArraySupport LITTLE = ByteArraySupport.littleEndian();
    private static final ByteArraySupport BIG = ByteArraySupport.bigEndian();

    /** Upper bound on mapped bytes, so a guest cannot exhaust the host heap. */
    public static final long MAX_MAPPED_BYTES =
            Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4 * 3);
    private static final long MAX_PAGES = MAX_MAPPED_BYTES >>> PAGE_SHIFT;

    private final Map<Long, byte[]> pages = new HashMap<>();
    private final Map<Long, Long> executablePageVersions = new HashMap<>();
    // Direct-mapped software TLBs. The write table only holds non-executable pages, so a
    // hit needs no code version update and every write to code takes the slow path.
    private static final int TLB_SIZE = 1024;
    private final long[] readPageNumbers = new long[TLB_SIZE];
    private final byte[][] readPages = new byte[TLB_SIZE][];
    private final long[] writePageNumbers = new long[TLB_SIZE];
    private final byte[][] writePages = new byte[TLB_SIZE][];
    private final long[] cachedExecPageNumbers = new long[TLB_SIZE];
    private final long[] cachedExecVersions = new long[TLB_SIZE];
    private long codeGeneration;

    public Memory() {
        java.util.Arrays.fill(readPageNumbers, Long.MIN_VALUE);
        java.util.Arrays.fill(writePageNumbers, Long.MIN_VALUE);
        java.util.Arrays.fill(cachedExecPageNumbers, Long.MIN_VALUE);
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
        long count = last - first + 1;
        if (count > MAX_PAGES || (count > MAX_PAGES - pages.size()
                && count - mappedPages(first, last) > MAX_PAGES - pages.size())) {
            throw new GuestMemoryLimitException(size);
        }
        for (long page = first; ; page++) {
            pages.computeIfAbsent(page, k -> new byte[PAGE_SIZE]);
            if (page == last) {
                break;
            }
        }
    }

    private long mappedPages(long first, long last) {
        long mapped = 0;
        for (long page = first; page <= last; page++) {
            if (pages.containsKey(page)) {
                mapped++;
            }
        }
        return mapped;
    }

    public boolean isMapped(long address) {
        return pages.containsKey(address >>> PAGE_SHIFT);
    }

    /** Fills a mapped region with zero bytes. */
    public void zero(long start, long size) {
        long done = 0;
        while (done < size) {
            long current = start + done;
            byte[] p = writePage(current, 1);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = (int) Math.min(size - done, PAGE_SIZE - inPage);
            java.util.Arrays.fill(p, inPage, inPage + chunk, (byte) 0);
            done += chunk;
        }
    }

    public void markExecutable(long start, long size) {
        if (size <= 0) return;
        long first = start >>> PAGE_SHIFT;
        long last = (start + size - 1) >>> PAGE_SHIFT;
        for (long page = first; ; page++) {
            executablePageVersions.putIfAbsent(page, 0L);
            int slot = (int) page & (TLB_SIZE - 1);
            if (writePageNumbers[slot] == page) {
                writePageNumbers[slot] = Long.MIN_VALUE;
            }
            if (page == last) break;
        }
    }

    public long codeGeneration() {
        return codeGeneration;
    }

    public long codeVersion(long address) {
        long page = address >>> PAGE_SHIFT;
        int slot = (int) page & (TLB_SIZE - 1);
        if (cachedExecPageNumbers[slot] == page) {
            return cachedExecVersions[slot];
        }
        Long version = executablePageVersions.get(page);
        if (version == null) {
            return -1L;
        }
        cachedExecPageNumbers[slot] = page;
        cachedExecVersions[slot] = version;
        return version;
    }

    private byte[] readPage(long address, int size) {
        long page = address >>> PAGE_SHIFT;
        int slot = (int) page & (TLB_SIZE - 1);
        if (readPageNumbers[slot] == page) {
            return readPages[slot];
        }
        return readPageSlow(address, size);
    }

    /** Returns the page for a write and, if it holds code, marks the code as changed. */
    private byte[] writePage(long address, int size) {
        long page = address >>> PAGE_SHIFT;
        int slot = (int) page & (TLB_SIZE - 1);
        if (writePageNumbers[slot] == page) {
            return writePages[slot];
        }
        return writePageSlow(address, size);
    }

    @TruffleBoundary
    private byte[] readPageSlow(long address, int size) {
        long page = address >>> PAGE_SHIFT;
        byte[] data = pages.get(page);
        if (data == null) {
            throw new MemoryFault(address, false, size);
        }
        int slot = (int) page & (TLB_SIZE - 1);
        readPageNumbers[slot] = page;
        readPages[slot] = data;
        return data;
    }

    @TruffleBoundary
    private byte[] writePageSlow(long address, int size) {
        long page = address >>> PAGE_SHIFT;
        byte[] data = pages.get(page);
        if (data == null) {
            throw new MemoryFault(address, true, size);
        }
        int slot = (int) page & (TLB_SIZE - 1);
        Long version = executablePageVersions.get(page);
        if (version == null) {
            writePageNumbers[slot] = page;
            writePages[slot] = data;
            return data;
        }
        executablePageVersions.put(page, version + 1);
        if (cachedExecPageNumbers[slot] == page) {
            cachedExecVersions[slot] = version + 1;
        }
        codeGeneration++;
        return data;
    }

    public int read8(long address) {
        byte[] p = readPage(address, 1);
        return p[(int) (address & PAGE_MASK)] & 0xFF;
    }

    public int read16(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = readPage(address, 2);
            return Short.toUnsignedInt(LITTLE.getShort(p, (int) (address & PAGE_MASK)));
        }
        return read16Crossing(address);
    }

    @TruffleBoundary
    private int read16Crossing(long address) {
        return read8(address) | (read8(address + 1) << 8);
    }

    public long read32(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = readPage(address, 4);
            return Integer.toUnsignedLong(LITTLE.getInt(p, (int) (address & PAGE_MASK)));
        }
        return read32Crossing(address);
    }

    @TruffleBoundary
    private long read32Crossing(long address) {
        return (read8(address)
                | (read8(address + 1) << 8)
                | (read8(address + 2) << 16)
                | ((long) read8(address + 3) << 24)) & 0xFFFF_FFFFL;
    }

    public long read64(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = readPage(address, 8);
            return LITTLE.getLong(p, (int) (address & PAGE_MASK));
        }
        return read64Crossing(address);
    }

    @TruffleBoundary
    private long read64Crossing(long address) {
        return read32(address) | (read32(address + 4) << 32);
    }

    public void write8(long address, int value) {
        byte[] p = writePage(address, 1);
        p[(int) (address & PAGE_MASK)] = (byte) value;
    }

    public void write16(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = writePage(address, 2);
            LITTLE.putShort(p, (int) (address & PAGE_MASK), (short) value);
            return;
        }
        write16Crossing(address, value);
    }

    @TruffleBoundary
    private void write16Crossing(long address, int value) {
        write8(address, value);
        write8(address + 1, value >>> 8);
    }

    public void write32(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = writePage(address, 4);
            LITTLE.putInt(p, (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write32Crossing(address, value);
    }

    @TruffleBoundary
    private void write32Crossing(long address, long value) {
        write8(address, (int) value);
        write8(address + 1, (int) (value >>> 8));
        write8(address + 2, (int) (value >>> 16));
        write8(address + 3, (int) (value >>> 24));
    }

    public void write64(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = writePage(address, 8);
            LITTLE.putLong(p, (int) (address & PAGE_MASK), value);
            return;
        }
        write64Crossing(address, value);
    }

    @TruffleBoundary
    private void write64Crossing(long address, long value) {
        write32(address, value);
        write32(address + 4, value >>> 32);
    }

    public int read16BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = readPage(address, 2);
            return Short.toUnsignedInt(BIG.getShort(p, (int) (address & PAGE_MASK)));
        }
        return read16BECrossing(address);
    }

    @TruffleBoundary
    private int read16BECrossing(long address) {
        return (read8(address) << 8) | read8(address + 1);
    }

    public long read32BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = readPage(address, 4);
            return Integer.toUnsignedLong(BIG.getInt(p, (int) (address & PAGE_MASK)));
        }
        return read32BECrossing(address);
    }

    @TruffleBoundary
    private long read32BECrossing(long address) {
        return ((long) read8(address) << 24)
                | (read8(address + 1) << 16)
                | (read8(address + 2) << 8)
                | read8(address + 3);
    }

    public long read64BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = readPage(address, 8);
            return BIG.getLong(p, (int) (address & PAGE_MASK));
        }
        return read64BECrossing(address);
    }

    @TruffleBoundary
    private long read64BECrossing(long address) {
        return (read32BE(address) << 32) | read32BE(address + 4);
    }

    public void write16BE(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = writePage(address, 2);
            BIG.putShort(p, (int) (address & PAGE_MASK), (short) value);
            return;
        }
        write16BECrossing(address, value);
    }

    @TruffleBoundary
    private void write16BECrossing(long address, int value) {
        write8(address, value >>> 8);
        write8(address + 1, value);
    }

    public void write32BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = writePage(address, 4);
            BIG.putInt(p, (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write32BECrossing(address, value);
    }

    @TruffleBoundary
    private void write32BECrossing(long address, long value) {
        write8(address, (int) (value >>> 24));
        write8(address + 1, (int) (value >>> 16));
        write8(address + 2, (int) (value >>> 8));
        write8(address + 3, (int) value);
    }

    public void write64BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = writePage(address, 8);
            BIG.putLong(p, (int) (address & PAGE_MASK), value);
            return;
        }
        write64BECrossing(address, value);
    }

    @TruffleBoundary
    private void write64BECrossing(long address, long value) {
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
            byte[] p = readPage(current, length);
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
            byte[] p = writePage(current, length);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = Math.min(length - done, PAGE_SIZE - inPage);
            System.arraycopy(source, offset + done, p, inPage, chunk);
            done += chunk;
        }
    }

    public void writeBytes(long address, byte[] source) {
        writeBytes(address, source, 0, source.length);
    }
}
