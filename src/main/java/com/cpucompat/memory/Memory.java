/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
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
    private static final VarHandle SHORT_LE = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle SHORT_BE = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle INT_BE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_BE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    /** Upper bound on mapped bytes, so a guest cannot exhaust the host heap. */
    public static final long MAX_MAPPED_BYTES =
            Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4 * 3);
    private static final long MAX_PAGES = MAX_MAPPED_BYTES >>> PAGE_SHIFT;

    private final Map<Long, byte[]> pages = new HashMap<>();
    private final Map<Long, Long> executablePageVersions = new HashMap<>();
    private static final int PAGE_CACHE_SIZE = 1024;
    private final long[] cachedPageNumbers = new long[PAGE_CACHE_SIZE];
    private final byte[][] cachedPages = new byte[PAGE_CACHE_SIZE][];
    private long hotPageNumber = Long.MIN_VALUE;
    private byte[] hotPage;
    private static final int EXEC_CACHE_SIZE = 1024;
    private final long[] cachedExecPageNumbers = new long[EXEC_CACHE_SIZE];
    private final long[] cachedExecVersions = new long[EXEC_CACHE_SIZE];
    private long badNonExecutableWritePage = Long.MIN_VALUE;
    private long codeGeneration;
    private static final int NON_EXEC_CACHE_SIZE = 64;
    private final long[] nonExecutableWritePages = new long[NON_EXEC_CACHE_SIZE];

    public Memory() {
        java.util.Arrays.fill(cachedPageNumbers, Long.MIN_VALUE);
        java.util.Arrays.fill(cachedExecPageNumbers, Long.MIN_VALUE);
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
            byte[] p = page(current, true, 1);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = (int) Math.min(size - done, PAGE_SIZE - inPage);
            java.util.Arrays.fill(p, inPage, inPage + chunk, (byte) 0);
            bumpCodeVersion(current);
            done += chunk;
        }
    }

    public void markExecutable(long start, long size) {
        if (size <= 0) return;
        long first = start >>> PAGE_SHIFT;
        long last = (start + size - 1) >>> PAGE_SHIFT;
        for (long page = first; ; page++) {
            executablePageVersions.putIfAbsent(page, 0L);
            nonExecutableWritePages[(int) page & (NON_EXEC_CACHE_SIZE - 1)] = Long.MIN_VALUE;
            if (page == badNonExecutableWritePage) {
                badNonExecutableWritePage = Long.MIN_VALUE;
            }
            if (page == last) break;
        }
    }

    public long codeGeneration() {
        return codeGeneration;
    }

    public long codeVersion(long address) {
        long page = address >>> PAGE_SHIFT;
        int slot = (int) page & (EXEC_CACHE_SIZE - 1);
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
            return Short.toUnsignedInt((short) SHORT_LE.get(p, (int) (address & PAGE_MASK)));
        }
        return read8(address) | (read8(address + 1) << 8);
    }

    public long read32(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, false, 4);
            return Integer.toUnsignedLong((int) INT_LE.get(p, (int) (address & PAGE_MASK)));
        }
        return (read8(address)
                | (read8(address + 1) << 8)
                | (read8(address + 2) << 16)
                | ((long) read8(address + 3) << 24)) & 0xFFFF_FFFFL;
    }

    public long read64(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = page(address, false, 8);
            return (long) LONG_LE.get(p, (int) (address & PAGE_MASK));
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
            SHORT_LE.set(p, (int) (address & PAGE_MASK), (short) value);
            bumpCodeVersion(address);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
    }

    public void write32(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, true, 4);
            INT_LE.set(p, (int) (address & PAGE_MASK), (int) value);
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
            LONG_LE.set(p, (int) (address & PAGE_MASK), value);
            bumpCodeVersion(address);
            return;
        }
        write32(address, value);
        write32(address + 4, value >>> 32);
    }

    public int read16BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = page(address, false, 2);
            return Short.toUnsignedInt((short) SHORT_BE.get(p, (int) (address & PAGE_MASK)));
        }
        return (read8(address) << 8) | read8(address + 1);
    }

    public long read32BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, false, 4);
            return Integer.toUnsignedLong((int) INT_BE.get(p, (int) (address & PAGE_MASK)));
        }
        return ((long) read8(address) << 24)
                | (read8(address + 1) << 16)
                | (read8(address + 2) << 8)
                | read8(address + 3);
    }

    public long read64BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = page(address, false, 8);
            return (long) LONG_BE.get(p, (int) (address & PAGE_MASK));
        }
        return (read32BE(address) << 32) | read32BE(address + 4);
    }

    public void write16BE(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            byte[] p = page(address, true, 2);
            SHORT_BE.set(p, (int) (address & PAGE_MASK), (short) value);
            bumpCodeVersion(address);
            return;
        }
        write8(address, value >>> 8);
        write8(address + 1, value);
    }

    public void write32BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            byte[] p = page(address, true, 4);
            INT_BE.set(p, (int) (address & PAGE_MASK), (int) value);
            bumpCodeVersion(address);
            return;
        }
        write8(address, (int) (value >>> 24));
        write8(address + 1, (int) (value >>> 16));
        write8(address + 2, (int) (value >>> 8));
        write8(address + 3, (int) value);
    }

    public void write64BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            byte[] p = page(address, true, 8);
            LONG_BE.set(p, (int) (address & PAGE_MASK), value);
            bumpCodeVersion(address);
            return;
        }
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
        if (page == badNonExecutableWritePage) {
            return;
        }
        int execSlot = (int) page & (NON_EXEC_CACHE_SIZE - 1);
        if (nonExecutableWritePages[execSlot] == page) {
            badNonExecutableWritePage = page;
            return;
        }
        Long version = executablePageVersions.get(page);
        if (version != null) {
            long next = version + 1;
            executablePageVersions.put(page, next);
            int slot = (int) page & (EXEC_CACHE_SIZE - 1);
            if (cachedExecPageNumbers[slot] == page) {
                cachedExecVersions[slot] = next;
            }
            codeGeneration++;
            badNonExecutableWritePage = Long.MIN_VALUE;
        } else {
            nonExecutableWritePages[execSlot] = page;
            badNonExecutableWritePage = page;
        }
    }

    public void writeBytes(long address, byte[] source) {
        writeBytes(address, source, 0, source.length);
    }
}
