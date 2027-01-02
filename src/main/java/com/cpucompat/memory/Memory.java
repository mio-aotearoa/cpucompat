/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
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
    private static final VarHandle LE_SHORT =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle BE_SHORT =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private static int leShort(byte[] data, int index) {
        return (short) LE_SHORT.get(data, index) & 0xFFFF;
    }

    private static long leInt(byte[] data, int index) {
        return (int) LE_INT.get(data, index) & 0xFFFF_FFFFL;
    }

    private static long leLong(byte[] data, int index) {
        return (long) LE_LONG.get(data, index);
    }

    private static void lePutShort(byte[] data, int index, int value) {
        LE_SHORT.set(data, index, (short) value);
    }

    private static void lePutInt(byte[] data, int index, int value) {
        LE_INT.set(data, index, value);
    }

    private static void lePutLong(byte[] data, int index, long value) {
        LE_LONG.set(data, index, value);
    }

    private static int beShort(byte[] data, int index) {
        return (short) BE_SHORT.get(data, index) & 0xFFFF;
    }

    private static long beInt(byte[] data, int index) {
        return (int) BE_INT.get(data, index) & 0xFFFF_FFFFL;
    }

    private static long beLong(byte[] data, int index) {
        return (long) BE_LONG.get(data, index);
    }

    private static void bePutShort(byte[] data, int index, int value) {
        BE_SHORT.set(data, index, (short) value);
    }

    private static void bePutInt(byte[] data, int index, int value) {
        BE_INT.set(data, index, value);
    }

    private static void bePutLong(byte[] data, int index, long value) {
        BE_LONG.set(data, index, value);
    }

    /** Upper bound on mapped bytes, so a guest cannot exhaust the host heap. */
    public static final long MAX_MAPPED_BYTES =
            Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4 * 3);
    private static final long MAX_PAGES = MAX_MAPPED_BYTES >>> PAGE_SHIFT;

    private final Map<Long, Page> pages = new HashMap<>();
    private final Map<Long, Long> executablePageVersions = new HashMap<>();
    // Direct-mapped caches of the page map. The write cache only holds non-executable
    // pages, so every write to code takes the slow path and changes the code version.
    private static final int CACHE_SIZE = 4096;
    private static final int CACHE_MASK = CACHE_SIZE - 1;
    private final Page[] readCache = new Page[CACHE_SIZE];
    private final Page[] writeCache = new Page[CACHE_SIZE];
    private final long[] cachedExecPageNumbers = new long[CACHE_SIZE];
    private final long[] cachedExecVersions = new long[CACHE_SIZE];
    private long codeGeneration;

    // Compiled code treats the windows as constants. Code that was compiled before a window
    // was added is still correct, because it falls back to the page map.
    private static final Window NO_WINDOW = new Window(0, 0);
    /** Most bytes that one window may reserve. */
    private static final long MAX_WINDOW_SIZE = Math.min(64L << 20, alignDown(Runtime.getRuntime().maxMemory() / 16));
    @CompilationFinal private Window imageWindow = NO_WINDOW;
    @CompilationFinal private Window stackWindow = NO_WINDOW;
    @CompilationFinal private Window mmapWindow = NO_WINDOW;

    /** Storage of one mapped page. */
    private record Page(long number, byte[] data, int offset) {
    }

    /**
     * A range of guest addresses with contiguous storage, so that an access needs no page
     * lookup. Pages in the range still have to be mapped one by one.
     */
    private static final class Window {
        static final byte READ = 1;
        static final byte READ_WRITE = 2;

        @CompilationFinal final long base;
        @CompilationFinal final long size;
        @CompilationFinal final byte[] data;
        /** What the fast path may do with each page; 0 if nothing. */
        @CompilationFinal final byte[] access;
        /** True when every page of the window is mapped and writable. */
        boolean dense;

        Window(long base, long size) {
            this.base = base;
            this.size = size;
            this.data = new byte[(int) size];
            this.access = new byte[(int) (size >>> PAGE_SHIFT)];
        }

        boolean contains(long address) {
            return Long.compareUnsigned(address - base, size) < 0;
        }

        /** Access to the page of an address; 0 if the address is outside of the window. */
        int accessTo(long address) {
            long page = (address - base) >>> PAGE_SHIFT;
            return Long.compareUnsigned(page, access.length) < 0 ? access[(int) page] : 0;
        }

        boolean canRead(long address) {
            return accessTo(address) != 0;
        }

        boolean canWrite(long address) {
            return accessTo(address) == READ_WRITE;
        }

        /** True when the whole access lies in this window and its page is mapped. */
        boolean canReadAll(long address) {
            return Long.compareUnsigned(address - base, size) < 0 && accessTo(address) != 0;
        }

        boolean canWriteAll(long address) {
            return Long.compareUnsigned(address - base, size) < 0 && accessTo(address) == READ_WRITE;
        }

        int index(long address) {
            return (int) (address - base);
        }

        /** True when the access is inside this window and all its bytes are in mapped pages. */
        boolean containsAll(long address, int n) {
            return size >= n && Long.compareUnsigned(address - base, size - (n - 1)) < 0;
        }

        /** True for a readable access that stays inside one mapped page. */
        boolean containsPage(long address, int n) {
            return size >= n
                    && Long.compareUnsigned(address - base, size - (n - 1)) < 0
                    && (address & PAGE_MASK) <= PAGE_SIZE - n
                    && access[(int) ((address - base) >>> PAGE_SHIFT)] != 0;
        }

        /** True for a writable access that stays inside one writable page. */
        boolean writablePage(long address, int n) {
            return size >= n
                    && Long.compareUnsigned(address - base, size - (n - 1)) < 0
                    && (address & PAGE_MASK) <= PAGE_SIZE - n
                    && access[(int) ((address - base) >>> PAGE_SHIFT)] == READ_WRITE;
        }
    }

    public Memory() {
        java.util.Arrays.fill(cachedExecPageNumbers, Long.MIN_VALUE);
    }

    /**
     * Clears all guest state so that the same memory object can run the program again.
     * The fast storage windows stay allocated; their mapped pages are zeroed.
     */
    public void reset() {
        for (Page page : pages.values()) {
            java.util.Arrays.fill(page.data, page.offset, page.offset + PAGE_SIZE, (byte) 0);
        }
        pages.clear();
        executablePageVersions.clear();
        java.util.Arrays.fill(readCache, null);
        java.util.Arrays.fill(writeCache, null);
        java.util.Arrays.fill(cachedExecPageNumbers, Long.MIN_VALUE);
        java.util.Arrays.fill(cachedExecVersions, 0L);
        codeGeneration = 0;
        for (Window window : new Window[] {imageWindow, stackWindow, mmapWindow}) {
            if (window.size > 0) {
                java.util.Arrays.fill(window.access, (byte) 0);
            }
        }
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
            if (!pages.containsKey(page)) {
                addPage(page);
            }
            if (page == last) {
                break;
            }
        }
    }

    private void addPage(long number) {
        long address = number << PAGE_SHIFT;
        Window window = windowOf(address);
        Page page;
        if (window == null) {
            page = new Page(number, new byte[PAGE_SIZE], 0);
        } else {
            page = new Page(number, window.data, window.index(address));
            window.access[window.index(address) >>> PAGE_SHIFT] =
                    executablePageVersions.containsKey(number) ? Window.READ : Window.READ_WRITE;
        }
        pages.put(number, page);
        int slot = (int) number & CACHE_MASK;
        readCache[slot] = page;
        if (!executablePageVersions.containsKey(number)) {
            writeCache[slot] = page;
        }
    }

    private Window windowOf(long address) {
        return imageWindow.contains(address) ? imageWindow
                : stackWindow.contains(address) ? stackWindow
                : mmapWindow.contains(address) ? mmapWindow : null;
    }

    /** Makes accesses to the program image and to the heap that grows after it fast. */
    public void optimizeImage(long start, long end, long heapReserve) {
        imageWindow = createWindow(start, end + heapReserve);
    }

    /** Makes accesses to the stack fast. */
    public void optimizeStack(long start, long end) {
        stackWindow = createWindow(start, end);
    }

    /** Makes accesses fast in a range that will hold mappings. Only the first call has an effect. */
    public void optimizeMappings(long start, long end) {
        if (mmapWindow == NO_WINDOW) {
            mmapWindow = createWindow(start, end);
        }
    }

    /** Creates a window and moves the pages that are already mapped there into it. */
    private Window createWindow(long start, long end) {
        long first = alignDown(start);
        long size = Math.min(alignUp(end) - first, MAX_WINDOW_SIZE);
        if (size <= 0 || first + size < first) {
            return NO_WINDOW;
        }
        for (Window other : new Window[] {imageWindow, stackWindow, mmapWindow}) {
            if (other.size > 0) {
                if (other.base == first && other.size == size) {
                    return other; // reuse the window of an earlier run of the same program
                }
                if (first < other.base + other.size && other.base < first + size) {
                    return NO_WINDOW;
                }
            }
        }
        Window window = new Window(first, size);
        for (long address = first; address < first + size; address += PAGE_SIZE) {
            long number = address >>> PAGE_SHIFT;
            Page old = pages.get(number);
            if (old != null) {
                int index = window.index(address);
                System.arraycopy(old.data, old.offset, window.data, index, PAGE_SIZE);
                pages.put(number, new Page(number, window.data, index));
                window.access[index >>> PAGE_SHIFT] =
                        executablePageVersions.containsKey(number) ? Window.READ : Window.READ_WRITE;
            }
        }
        boolean dense = true;
        for (long address = first; address < first + size; address += PAGE_SIZE) {
            long number = address >>> PAGE_SHIFT;
            if (!pages.containsKey(number)
                    || window.access[window.index(address) >>> PAGE_SHIFT] != Window.READ_WRITE) {
                dense = false;
                break;
            }
        }
        window.dense = dense;
        java.util.Arrays.fill(readCache, null);
        java.util.Arrays.fill(writeCache, null);
        return window;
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
            Page p = writePage(current, 1);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = (int) Math.min(size - done, PAGE_SIZE - inPage);
            java.util.Arrays.fill(p.data, p.offset + inPage, p.offset + inPage + chunk, (byte) 0);
            done += chunk;
        }
    }

    public void markExecutable(long start, long size) {
        if (size <= 0) return;
        long first = start >>> PAGE_SHIFT;
        long last = (start + size - 1) >>> PAGE_SHIFT;
        for (long page = first; ; page++) {
            executablePageVersions.putIfAbsent(page, 0L);
            int slot = (int) page & CACHE_MASK;
            writeCache[slot] = null;
            Window window = windowOf(page << PAGE_SHIFT);
            if (window != null && pages.containsKey(page)) {
                window.access[window.index(page << PAGE_SHIFT) >>> PAGE_SHIFT] = Window.READ;
                window.dense = false;
            }
            if (page == last) break;
        }
    }

    public long codeGeneration() {
        return codeGeneration;
    }

    public long codeVersion(long address) {
        long page = address >>> PAGE_SHIFT;
        int slot = (int) page & CACHE_MASK;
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

    private Page readPage(long address, int size) {
        long number = address >>> PAGE_SHIFT;
        int slot = (int) number & CACHE_MASK;
        Page page = readCache[slot];
        if (page == null || page.number != number) {
            page = pages.get(number);
            if (page == null) {
                throw new MemoryFault(address, false, size);
            }
            readCache[slot] = page;
        }
        return page;
    }

    /** Returns the page for a write and, if it holds code, marks the code as changed. */
    private Page writePage(long address, int size) {
        long number = address >>> PAGE_SHIFT;
        int slot = (int) number & CACHE_MASK;
        Page page = writeCache[slot];
        if (page != null && page.number == number) {
            return page;
        }
        page = pages.get(number);
        if (page == null) {
            throw new MemoryFault(address, true, size);
        }
        Long version = executablePageVersions.get(number);
        if (version == null) {
            writeCache[slot] = page;
            return page;
        }
        executablePageVersions.put(number, version + 1);
        if (cachedExecPageNumbers[slot] == number) {
            cachedExecVersions[slot] = version + 1;
        }
        codeGeneration++;
        return page;
    }

    public int read8(long address) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 1)
                    : stackWindow.containsPage(address, 1))
                : stackWindow.containsPage(address, 1)) {
            return stackWindow.data[stackWindow.index(address)] & 0xFF;
        }
        if (imageWindow.containsPage(address, 1)) {
            return imageWindow.data[imageWindow.index(address)] & 0xFF;
        }
        if (mmapWindow.containsPage(address, 1)) {
            return mmapWindow.data[mmapWindow.index(address)] & 0xFF;
        }
        return read8Slow(address);
    }




    @TruffleBoundary
    private int read8Slow(long address) {
        Page page = readPage(address, 1);
        return page.data[page.offset + (int) (address & PAGE_MASK)] & 0xFF;
    }

    public void write8(long address, int value) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 1)
                    : stackWindow.containsPage(address, 1))
                : stackWindow.writablePage(address, 1)) {
            stackWindow.data[stackWindow.index(address)] = (byte) value;
        } else if (imageWindow.writablePage(address, 1)) {
            imageWindow.data[imageWindow.index(address)] = (byte) value;
        } else if (mmapWindow.writablePage(address, 1)) {
            mmapWindow.data[mmapWindow.index(address)] = (byte) value;
        } else {
            write8Slow(address, value);
        }
    }




    @TruffleBoundary
    private void write8Slow(long address, int value) {
        Page page = writePage(address, 1);
        page.data[page.offset + (int) (address & PAGE_MASK)] = (byte) value;
    }

    public int read16(long address) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.containsPage(address, 2))
                : stackWindow.containsPage(address, 2)) {
            return leShort(stackWindow.data, stackWindow.index(address));
        }
        if (imageWindow.containsPage(address, 2)) {
            return leShort(imageWindow.data, imageWindow.index(address));
        }
        if (mmapWindow.containsPage(address, 2)) {
            return leShort(mmapWindow.data, mmapWindow.index(address));
        }
        return read16Slow(address);
    }




    @TruffleBoundary
    private int read16Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = readPage(address, 2);
            return leShort(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read8(address) | (read8(address + 1) << 8);
    }

    public void write16(long address, int value) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.containsPage(address, 2))
                : stackWindow.writablePage(address, 2)) {
            lePutShort(stackWindow.data, stackWindow.index(address), value);
        } else if (imageWindow.writablePage(address, 2)) {
            lePutShort(imageWindow.data, imageWindow.index(address), value);
        } else if (mmapWindow.writablePage(address, 2)) {
            lePutShort(mmapWindow.data, mmapWindow.index(address), value);
        } else {
            write16Slow(address, value);
        }
    }




    @TruffleBoundary
    private void write16Slow(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = writePage(address, 2);
            lePutShort(page.data, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
    }

    public long read32(long address) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.containsPage(address, 4))
                : stackWindow.containsPage(address, 4)) {
            return leInt(stackWindow.data, stackWindow.index(address));
        }
        if (imageWindow.containsPage(address, 4)) {
            return leInt(imageWindow.data, imageWindow.index(address));
        }
        if (mmapWindow.containsPage(address, 4)) {
            return leInt(mmapWindow.data, mmapWindow.index(address));
        }
        return read32Slow(address);
    }




    @TruffleBoundary
    private long read32Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = readPage(address, 4);
            return leInt(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read16(address) | ((long) read16(address + 2) << 16);
    }

    public void write32(long address, long value) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.containsPage(address, 4))
                : stackWindow.writablePage(address, 4)) {
            lePutInt(stackWindow.data, stackWindow.index(address), (int) value);
        } else if (imageWindow.writablePage(address, 4)) {
            lePutInt(imageWindow.data, imageWindow.index(address), (int) value);
        } else if (mmapWindow.writablePage(address, 4)) {
            lePutInt(mmapWindow.data, mmapWindow.index(address), (int) value);
        } else {
            write32Slow(address, value);
        }
    }




    @TruffleBoundary
    private void write32Slow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = writePage(address, 4);
            lePutInt(page.data, page.offset + (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write16(address, (int) value);
        write16(address + 2, (int) (value >>> 16));
    }

    public long read64(long address) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.containsPage(address, 8))
                : stackWindow.containsPage(address, 8)) {
            return leLong(stackWindow.data, stackWindow.index(address));
        }
        if (imageWindow.containsPage(address, 8)) {
            return leLong(imageWindow.data, imageWindow.index(address));
        }
        if (mmapWindow.containsPage(address, 8)) {
            return leLong(mmapWindow.data, mmapWindow.index(address));
        }
        return read64Slow(address);
    }




    @TruffleBoundary
    private long read64Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = readPage(address, 8);
            return leLong(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read32(address) | (read32(address + 4) << 32);
    }

    public void write64(long address, long value) {
        if (stackWindow.dense ? (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.containsPage(address, 8))
                : stackWindow.writablePage(address, 8)) {
            lePutLong(stackWindow.data, stackWindow.index(address), value);
        } else if (imageWindow.writablePage(address, 8)) {
            lePutLong(imageWindow.data, imageWindow.index(address), value);
        } else if (mmapWindow.writablePage(address, 8)) {
            lePutLong(mmapWindow.data, mmapWindow.index(address), value);
        } else {
            write64Slow(address, value);
        }
    }




    @TruffleBoundary
    private void write64Slow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = writePage(address, 8);
            lePutLong(page.data, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write32(address, value);
        write32(address + 4, value >>> 32);
    }

    public int read16BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.containsPage(address, 2))) {
                return beShort(stackWindow.data, stackWindow.index(address));
            }
            if (imageWindow.containsPage(address, 2)) {
                return beShort(imageWindow.data, imageWindow.index(address));
            }
            if (mmapWindow.containsPage(address, 2)) {
                return beShort(mmapWindow.data, mmapWindow.index(address));
            }
        }
        return read16BESlow(address);
    }



    @TruffleBoundary
    private int read16BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = readPage(address, 2);
            return beShort(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read8(address + 1) | (read8(address) << 8);
    }

    public void write16BE(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.writablePage(address, 2))) {
                bePutShort(stackWindow.data, stackWindow.index(address), value);
                return;
            }
            if (imageWindow.writablePage(address, 2)) {
                bePutShort(imageWindow.data, imageWindow.index(address), value);
                return;
            }
            if (mmapWindow.writablePage(address, 2)) {
                bePutShort(mmapWindow.data, mmapWindow.index(address), value);
                return;
            }
        }
        write16BESlow(address, value);
    }



    @TruffleBoundary
    private void write16BESlow(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = writePage(address, 2);
            bePutShort(page.data, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write8(address, value >>> 8);
        write8(address + 1, value);
    }

    public long read32BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.containsPage(address, 4))) {
                return beInt(stackWindow.data, stackWindow.index(address));
            }
            if (imageWindow.containsPage(address, 4)) {
                return beInt(imageWindow.data, imageWindow.index(address));
            }
            if (mmapWindow.containsPage(address, 4)) {
                return beInt(mmapWindow.data, mmapWindow.index(address));
            }
        }
        return read32BESlow(address);
    }



    @TruffleBoundary
    private long read32BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = readPage(address, 4);
            return beInt(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read16BE(address + 2) | ((long) read16BE(address) << 16);
    }

    public void write32BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.writablePage(address, 4))) {
                bePutInt(stackWindow.data, stackWindow.index(address), (int) value);
                return;
            }
            if (imageWindow.writablePage(address, 4)) {
                bePutInt(imageWindow.data, imageWindow.index(address), (int) value);
                return;
            }
            if (mmapWindow.writablePage(address, 4)) {
                bePutInt(mmapWindow.data, mmapWindow.index(address), (int) value);
                return;
            }
        }
        write32BESlow(address, value);
    }



    @TruffleBoundary
    private void write32BESlow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = writePage(address, 4);
            bePutInt(page.data, page.offset + (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write16BE(address, (int) (value >>> 16));
        write16BE(address + 2, (int) value);
    }

    public long read64BE(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.containsPage(address, 8))) {
                return beLong(stackWindow.data, stackWindow.index(address));
            }
            if (imageWindow.containsPage(address, 8)) {
                return beLong(imageWindow.data, imageWindow.index(address));
            }
            if (mmapWindow.containsPage(address, 8)) {
                return beLong(mmapWindow.data, mmapWindow.index(address));
            }
        }
        return read64BESlow(address);
    }



    @TruffleBoundary
    private long read64BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = readPage(address, 8);
            return beLong(page.data, page.offset + (int) (address & PAGE_MASK));
        }
        return read32BE(address + 4) | (read32BE(address) << 32);
    }

    public void write64BE(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            if ((stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.writablePage(address, 8))) {
                bePutLong(stackWindow.data, stackWindow.index(address), value);
                return;
            }
            if (imageWindow.writablePage(address, 8)) {
                bePutLong(imageWindow.data, imageWindow.index(address), value);
                return;
            }
            if (mmapWindow.writablePage(address, 8)) {
                bePutLong(mmapWindow.data, mmapWindow.index(address), value);
                return;
            }
        }
        write64BESlow(address, value);
    }



    @TruffleBoundary
    private void write64BESlow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = writePage(address, 8);
            bePutLong(page.data, page.offset + (int) (address & PAGE_MASK), value);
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
            Page p = readPage(current, length);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = Math.min(length - done, PAGE_SIZE - inPage);
            System.arraycopy(p.data, p.offset + inPage, destination, offset + done, chunk);
            done += chunk;
        }
    }

    public void writeBytes(long address, byte[] source, int offset, int length) {
        int done = 0;
        while (done < length) {
            long current = address + done;
            Page p = writePage(current, length);
            int inPage = (int) (current & PAGE_MASK);
            int chunk = Math.min(length - done, PAGE_SIZE - inPage);
            System.arraycopy(source, offset + done, p.data, p.offset + inPage, chunk);
            done += chunk;
        }
    }

    public void writeBytes(long address, byte[] source) {
        writeBytes(address, source, 0, source.length);
    }
}
