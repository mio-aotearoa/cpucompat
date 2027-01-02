/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Sparse guest memory. Pages are 4 KiB and allocated on demand. In trusted mode,
 * storage lives in native memory from an {@link Arena} and hot accesses use raw
 * pointers. In safe mode, storage lives in managed Java arrays. An access to a page
 * that was never mapped raises {@link MemoryFault}.
 */
public abstract class Memory implements AutoCloseable {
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

    private static final ValueLayout.OfShort LE_SHORT_LAYOUT =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt LE_INT_LAYOUT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LE_LONG_LAYOUT =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfShort BE_SHORT_LAYOUT =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfInt BE_INT_LAYOUT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong BE_LONG_LAYOUT =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    private static int load8(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return segment.get(ValueLayout.JAVA_BYTE, index) & 0xFF;
        }
        return data[index] & 0xFF;
    }

    private static void store8(byte[] data, MemorySegment segment, int index, int value) {
        if (segment != null) {
            segment.set(ValueLayout.JAVA_BYTE, index, (byte) value);
        } else {
            data[index] = (byte) value;
        }
    }

    private static int load16(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (short) segment.get(LE_SHORT_LAYOUT, index) & 0xFFFF;
        }
        return (short) LE_SHORT.get(data, index) & 0xFFFF;
    }

    private static void store16(byte[] data, MemorySegment segment, int index, int value) {
        if (segment != null) {
            segment.set(LE_SHORT_LAYOUT, index, (short) value);
        } else {
            LE_SHORT.set(data, index, (short) value);
        }
    }

    private static long load32(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (int) segment.get(LE_INT_LAYOUT, index) & 0xFFFF_FFFFL;
        }
        return (int) LE_INT.get(data, index) & 0xFFFF_FFFFL;
    }

    private static void store32(byte[] data, MemorySegment segment, int index, int value) {
        if (segment != null) {
            segment.set(LE_INT_LAYOUT, index, value);
        } else {
            LE_INT.set(data, index, value);
        }
    }

    private static long load64(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (long) segment.get(LE_LONG_LAYOUT, index);
        }
        return (long) LE_LONG.get(data, index);
    }

    private static void store64(byte[] data, MemorySegment segment, int index, long value) {
        if (segment != null) {
            segment.set(LE_LONG_LAYOUT, index, value);
        } else {
            LE_LONG.set(data, index, value);
        }
    }

    private static int load16BE(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (short) segment.get(BE_SHORT_LAYOUT, index) & 0xFFFF;
        }
        return (short) BE_SHORT.get(data, index) & 0xFFFF;
    }

    private static void store16BE(byte[] data, MemorySegment segment, int index, int value) {
        if (segment != null) {
            segment.set(BE_SHORT_LAYOUT, index, (short) value);
        } else {
            BE_SHORT.set(data, index, (short) value);
        }
    }

    private static long load32BE(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (int) segment.get(BE_INT_LAYOUT, index) & 0xFFFF_FFFFL;
        }
        return (int) BE_INT.get(data, index) & 0xFFFF_FFFFL;
    }

    private static void store32BE(byte[] data, MemorySegment segment, int index, int value) {
        if (segment != null) {
            segment.set(BE_INT_LAYOUT, index, value);
        } else {
            BE_INT.set(data, index, value);
        }
    }

    private static long load64BE(byte[] data, MemorySegment segment, int index) {
        if (segment != null) {
            return (long) segment.get(BE_LONG_LAYOUT, index);
        }
        return (long) BE_LONG.get(data, index);
    }

    private static void store64BE(byte[] data, MemorySegment segment, int index, long value) {
        if (segment != null) {
            segment.set(BE_LONG_LAYOUT, index, value);
        } else {
            BE_LONG.set(data, index, value);
        }
    }

    /** Upper bound on mapped bytes, so a guest cannot exhaust the host heap. */
    public static final long MAX_MAPPED_BYTES =
            Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4 * 3);
    private static final long MAX_PAGES = MAX_MAPPED_BYTES >>> PAGE_SHIFT;

    private static final sun.misc.Unsafe UNSAFE = unsafe();

    private static sun.misc.Unsafe unsafe() {
        try {
            java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final Cleaner CLEANER = Cleaner.create();
    private final boolean trusted;
    private final Arena arena;
    private final Cleaner.Cleanable cleanable;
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
    private static final Window NO_WINDOW = new Window(0, 0, new byte[0], null, 0);
    /** Most bytes that one window may reserve. */
    private static final long MAX_WINDOW_SIZE = Math.min(64L << 20, alignDown(Runtime.getRuntime().maxMemory() / 16));
    @CompilationFinal Window imageWindow = NO_WINDOW;
    @CompilationFinal Window stackWindow = NO_WINDOW;
    @CompilationFinal Window mmapWindow = NO_WINDOW;

    /** Storage of one mapped page. */
    private record Page(long number, byte[] data, MemorySegment segment, int offset) {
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
        @CompilationFinal final MemorySegment segment;
        @CompilationFinal final long address;
        /** What the fast path may do with each page; 0 if nothing. */
        @CompilationFinal final byte[] access;
        /** True when every page of the window is mapped and writable. */
        boolean dense;

        Window(long base, long size, byte[] data, MemorySegment segment, long address) {
            this.base = base;
            this.size = size;
            this.data = data;
            this.segment = segment;
            this.address = address;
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

    /** Creates trusted native memory on little-endian hosts, or safe memory otherwise. */
    public static Memory create() {
        return create(true);
    }

    /** Creates trusted native memory or safe managed memory. */
    public static Memory create(boolean trusted) {
        if (trusted && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
            return new NativeMemory();
        }
        return new ManagedMemory();
    }

    protected Memory(boolean trusted) {
        this.trusted = trusted;
        if (trusted) {
            Arena shared = Arena.ofShared();
            this.arena = shared;
            this.cleanable = CLEANER.register(this, closeAction(shared));
        } else {
            this.arena = null;
            this.cleanable = null;
        }
        java.util.Arrays.fill(cachedExecPageNumbers, Long.MIN_VALUE);
    }

    private static Runnable closeAction(Arena arena) {
        return arena::close;
    }

    @Override
    public void close() {
        if (cleanable != null) {
            cleanable.clean();
        }
    }

    /**
     * Clears all guest state so that the same memory object can run the program again.
     * The fast storage windows stay allocated; their mapped pages are zeroed.
     */
    public void reset() {
        for (Page page : pages.values()) {
            if (page.segment != null) {
                page.segment.asSlice(page.offset, PAGE_SIZE).fill((byte) 0);
            } else {
                java.util.Arrays.fill(page.data, page.offset, page.offset + PAGE_SIZE, (byte) 0);
            }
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
            if (trusted) {
                page = new Page(number, null, arena.allocate(PAGE_SIZE, 1), 0);
            } else {
                page = new Page(number, new byte[PAGE_SIZE], null, 0);
            }
        } else {
            page = new Page(number, window.data, window.segment, window.index(address));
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
        Window window;
        if (trusted) {
            MemorySegment block = arena.allocate(size, 8);
            window = new Window(first, size, null, block, block.address());
        } else {
            window = new Window(first, size, new byte[(int) size], null, 0);
        }
        for (long address = first; address < first + size; address += PAGE_SIZE) {
            long number = address >>> PAGE_SHIFT;
            Page old = pages.get(number);
            if (old != null) {
                int index = window.index(address);
                if (old.segment != null) {
                    MemorySegment.copy(old.segment, old.offset, window.segment, index, PAGE_SIZE);
                } else {
                    System.arraycopy(old.data, old.offset, window.data, index, PAGE_SIZE);
                }
                pages.put(number, new Page(number, window.data, window.segment, index));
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
            if (p.segment != null) {
                p.segment.asSlice(p.offset + inPage, chunk).fill((byte) 0);
            } else {
                java.util.Arrays.fill(p.data, p.offset + inPage, p.offset + inPage + chunk, (byte) 0);
            }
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






















    public abstract int read8(long address);
    public abstract void write8(long address, int value);
    public abstract int read16(long address);
    public abstract void write16(long address, int value);
    public abstract long read32(long address);
    public abstract void write32(long address, long value);
    public abstract long read64(long address);
    public abstract void write64(long address, long value);
    public abstract int read16BE(long address);
    public abstract void write16BE(long address, int value);
    public abstract long read32BE(long address);
    public abstract void write32BE(long address, long value);
    public abstract long read64BE(long address);
    public abstract void write64BE(long address, long value);

    @TruffleBoundary
    protected int read8Slow(long address) {
        Page page = readPage(address, 1);
        return load8(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
    }








    @TruffleBoundary
    protected void write8Slow(long address, int value) {
        Page page = writePage(address, 1);
        store8(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), value);
    }








    @TruffleBoundary
    protected int read16Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = readPage(address, 2);
            return load16(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read8(address) | (read8(address + 1) << 8);
    }








    @TruffleBoundary
    protected void write16Slow(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = writePage(address, 2);
            store16(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write8(address, value);
        write8(address + 1, value >>> 8);
    }








    @TruffleBoundary
    protected long read32Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = readPage(address, 4);
            return load32(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read16(address) | ((long) read16(address + 2) << 16);
    }








    @TruffleBoundary
    protected void write32Slow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = writePage(address, 4);
            store32(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write16(address, (int) value);
        write16(address + 2, (int) (value >>> 16));
    }








    @TruffleBoundary
    protected long read64Slow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = readPage(address, 8);
            return load64(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read32(address) | (read32(address + 4) << 32);
    }








    @TruffleBoundary
    protected void write64Slow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = writePage(address, 8);
            store64(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write32(address, value);
        write32(address + 4, value >>> 32);
    }







    @TruffleBoundary
    protected int read16BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = readPage(address, 2);
            return load16BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read8(address + 1) | (read8(address) << 8);
    }







    @TruffleBoundary
    protected void write16BESlow(long address, int value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
            Page page = writePage(address, 2);
            store16BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), value);
            return;
        }
        write8(address, value >>> 8);
        write8(address + 1, value);
    }







    @TruffleBoundary
    protected long read32BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = readPage(address, 4);
            return load32BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read16BE(address + 2) | ((long) read16BE(address) << 16);
    }







    @TruffleBoundary
    protected void write32BESlow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
            Page page = writePage(address, 4);
            store32BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), (int) value);
            return;
        }
        write16BE(address, (int) (value >>> 16));
        write16BE(address + 2, (int) value);
    }







    @TruffleBoundary
    protected long read64BESlow(long address) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = readPage(address, 8);
            return load64BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK));
        }
        return read32BE(address + 4) | (read32BE(address) << 32);
    }







    @TruffleBoundary
    protected void write64BESlow(long address, long value) {
        if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
            Page page = writePage(address, 8);
            store64BE(page.data, page.segment, page.offset + (int) (address & PAGE_MASK), value);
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
            if (p.segment != null) {
                MemorySegment.copy(p.segment, ValueLayout.JAVA_BYTE, p.offset + inPage,
                        destination, offset + done, chunk);
            } else {
                System.arraycopy(p.data, p.offset + inPage, destination, offset + done, chunk);
            }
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
            if (p.segment != null) {
                MemorySegment.copy(source, offset + done, p.segment, ValueLayout.JAVA_BYTE,
                        p.offset + inPage, chunk);
            } else {
                System.arraycopy(source, offset + done, p.data, p.offset + inPage, chunk);
            }
            done += chunk;
        }
    }

    public void writeBytes(long address, byte[] source) {
        writeBytes(address, source, 0, source.length);
    }
    /** Safe mode: guest storage lives in managed Java arrays. */
    private static final class ManagedMemory extends Memory {
        ManagedMemory() {
            super(false);
        }

        @Override
        public int read8(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 1)
                    : stackWindow.containsPage(address, 1)) {
                return (stackWindow.data[stackWindow.index(address)] & 0xFF);
            }
            if (imageWindow.containsPage(address, 1)) {
                return (imageWindow.data[imageWindow.index(address)] & 0xFF);
            }
            if (mmapWindow.containsPage(address, 1)) {
                return (mmapWindow.data[mmapWindow.index(address)] & 0xFF);
            }
            return read8Slow(address);
        }

        @Override
        public void write8(long address, int value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 1)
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

        @Override
        public int read16(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.containsPage(address, 2)) {
                return (short) LE_SHORT.get(stackWindow.data, stackWindow.index(address)) & 0xFFFF;
            }
            if (imageWindow.containsPage(address, 2)) {
                return (short) LE_SHORT.get(imageWindow.data, imageWindow.index(address)) & 0xFFFF;
            }
            if (mmapWindow.containsPage(address, 2)) {
                return (short) LE_SHORT.get(mmapWindow.data, mmapWindow.index(address)) & 0xFFFF;
            }
            return read16Slow(address);
        }

        @Override
        public void write16(long address, int value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.writablePage(address, 2)) {
                LE_SHORT.set(stackWindow.data, stackWindow.index(address), (short) value);
            } else if (imageWindow.writablePage(address, 2)) {
                LE_SHORT.set(imageWindow.data, imageWindow.index(address), (short) value);
            } else if (mmapWindow.writablePage(address, 2)) {
                LE_SHORT.set(mmapWindow.data, mmapWindow.index(address), (short) value);
            } else {
                write16Slow(address, value);
            }
        }

        @Override
        public long read32(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.containsPage(address, 4)) {
                return (int) LE_INT.get(stackWindow.data, stackWindow.index(address)) & 0xFFFF_FFFFL;
            }
            if (imageWindow.containsPage(address, 4)) {
                return (int) LE_INT.get(imageWindow.data, imageWindow.index(address)) & 0xFFFF_FFFFL;
            }
            if (mmapWindow.containsPage(address, 4)) {
                return (int) LE_INT.get(mmapWindow.data, mmapWindow.index(address)) & 0xFFFF_FFFFL;
            }
            return read32Slow(address);
        }

        @Override
        public void write32(long address, long value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.writablePage(address, 4)) {
                LE_INT.set(stackWindow.data, stackWindow.index(address), (int) value);
            } else if (imageWindow.writablePage(address, 4)) {
                LE_INT.set(imageWindow.data, imageWindow.index(address), (int) value);
            } else if (mmapWindow.writablePage(address, 4)) {
                LE_INT.set(mmapWindow.data, mmapWindow.index(address), (int) value);
            } else {
                write32Slow(address, value);
            }
        }

        @Override
        public long read64(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.containsPage(address, 8)) {
                return (long) LE_LONG.get(stackWindow.data, stackWindow.index(address));
            }
            if (imageWindow.containsPage(address, 8)) {
                return (long) LE_LONG.get(imageWindow.data, imageWindow.index(address));
            }
            if (mmapWindow.containsPage(address, 8)) {
                return (long) LE_LONG.get(mmapWindow.data, mmapWindow.index(address));
            }
            return read64Slow(address);
        }

        @Override
        public void write64(long address, long value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.writablePage(address, 8)) {
                LE_LONG.set(stackWindow.data, stackWindow.index(address), value);
            } else if (imageWindow.writablePage(address, 8)) {
                LE_LONG.set(imageWindow.data, imageWindow.index(address), value);
            } else if (mmapWindow.writablePage(address, 8)) {
                LE_LONG.set(mmapWindow.data, mmapWindow.index(address), value);
            } else {
                write64Slow(address, value);
            }
        }

        @Override
        public int read16BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                        : stackWindow.containsPage(address, 2)) {
                    return (short) BE_SHORT.get(stackWindow.data, stackWindow.index(address)) & 0xFFFF;
                }
                if (imageWindow.containsPage(address, 2)) {
                    return (short) BE_SHORT.get(imageWindow.data, imageWindow.index(address)) & 0xFFFF;
                }
                if (mmapWindow.containsPage(address, 2)) {
                    return (short) BE_SHORT.get(mmapWindow.data, mmapWindow.index(address)) & 0xFFFF;
                }
            }
            return read16BESlow(address);
        }

        @Override
        public void write16BE(long address, int value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                        : stackWindow.writablePage(address, 2)) {
                    BE_SHORT.set(stackWindow.data, stackWindow.index(address), (short) value);
                    return;
                }
                if (imageWindow.writablePage(address, 2)) {
                    BE_SHORT.set(imageWindow.data, imageWindow.index(address), (short) value);
                    return;
                }
                if (mmapWindow.writablePage(address, 2)) {
                    BE_SHORT.set(mmapWindow.data, mmapWindow.index(address), (short) value);
                    return;
                }
            }
            write16BESlow(address, value);
        }

        @Override
        public long read32BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                        : stackWindow.containsPage(address, 4)) {
                    return (int) BE_INT.get(stackWindow.data, stackWindow.index(address)) & 0xFFFF_FFFFL;
                }
                if (imageWindow.containsPage(address, 4)) {
                    return (int) BE_INT.get(imageWindow.data, imageWindow.index(address)) & 0xFFFF_FFFFL;
                }
                if (mmapWindow.containsPage(address, 4)) {
                    return (int) BE_INT.get(mmapWindow.data, mmapWindow.index(address)) & 0xFFFF_FFFFL;
                }
            }
            return read32BESlow(address);
        }

        @Override
        public void write32BE(long address, long value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                        : stackWindow.writablePage(address, 4)) {
                    BE_INT.set(stackWindow.data, stackWindow.index(address), (int) value);
                    return;
                }
                if (imageWindow.writablePage(address, 4)) {
                    BE_INT.set(imageWindow.data, imageWindow.index(address), (int) value);
                    return;
                }
                if (mmapWindow.writablePage(address, 4)) {
                    BE_INT.set(mmapWindow.data, mmapWindow.index(address), (int) value);
                    return;
                }
            }
            write32BESlow(address, value);
        }

        @Override
        public long read64BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                        : stackWindow.containsPage(address, 8)) {
                    return (long) BE_LONG.get(stackWindow.data, stackWindow.index(address));
                }
                if (imageWindow.containsPage(address, 8)) {
                    return (long) BE_LONG.get(imageWindow.data, imageWindow.index(address));
                }
                if (mmapWindow.containsPage(address, 8)) {
                    return (long) BE_LONG.get(mmapWindow.data, mmapWindow.index(address));
                }
            }
            return read64BESlow(address);
        }

        @Override
        public void write64BE(long address, long value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                        : stackWindow.writablePage(address, 8)) {
                    BE_LONG.set(stackWindow.data, stackWindow.index(address), value);
                    return;
                }
                if (imageWindow.writablePage(address, 8)) {
                    BE_LONG.set(imageWindow.data, imageWindow.index(address), value);
                    return;
                }
                if (mmapWindow.writablePage(address, 8)) {
                    BE_LONG.set(mmapWindow.data, mmapWindow.index(address), value);
                    return;
                }
            }
            write64BESlow(address, value);
        }

    }

    /** Trusted mode: guest storage lives in off-heap native memory. */
    private static final class NativeMemory extends Memory {
        NativeMemory() {
            super(true);
        }

        @Override
        public int read8(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 1)
                    : stackWindow.containsPage(address, 1)) {
                return UNSAFE.getByte(stackWindow.address + stackWindow.index(address)) & 0xFF;
            }
            if (imageWindow.containsPage(address, 1)) {
                return UNSAFE.getByte(imageWindow.address + imageWindow.index(address)) & 0xFF;
            }
            if (mmapWindow.containsPage(address, 1)) {
                return UNSAFE.getByte(mmapWindow.address + mmapWindow.index(address)) & 0xFF;
            }
            return read8Slow(address);
        }

        @Override
        public void write8(long address, int value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 1)
                    : stackWindow.writablePage(address, 1)) {
                UNSAFE.putByte(stackWindow.address + stackWindow.index(address), (byte) value);
            } else if (imageWindow.writablePage(address, 1)) {
                UNSAFE.putByte(imageWindow.address + imageWindow.index(address), (byte) value);
            } else if (mmapWindow.writablePage(address, 1)) {
                UNSAFE.putByte(mmapWindow.address + mmapWindow.index(address), (byte) value);
            } else {
                write8Slow(address, value);
            }
        }

        @Override
        public int read16(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.containsPage(address, 2)) {
                return (short) UNSAFE.getShort(stackWindow.address + stackWindow.index(address)) & 0xFFFF;
            }
            if (imageWindow.containsPage(address, 2)) {
                return (short) UNSAFE.getShort(imageWindow.address + imageWindow.index(address)) & 0xFFFF;
            }
            if (mmapWindow.containsPage(address, 2)) {
                return (short) UNSAFE.getShort(mmapWindow.address + mmapWindow.index(address)) & 0xFFFF;
            }
            return read16Slow(address);
        }

        @Override
        public void write16(long address, int value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                    : stackWindow.writablePage(address, 2)) {
                UNSAFE.putShort(stackWindow.address + stackWindow.index(address), (short) value);
            } else if (imageWindow.writablePage(address, 2)) {
                UNSAFE.putShort(imageWindow.address + imageWindow.index(address), (short) value);
            } else if (mmapWindow.writablePage(address, 2)) {
                UNSAFE.putShort(mmapWindow.address + mmapWindow.index(address), (short) value);
            } else {
                write16Slow(address, value);
            }
        }

        @Override
        public long read32(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.containsPage(address, 4)) {
                return (int) UNSAFE.getInt(stackWindow.address + stackWindow.index(address)) & 0xFFFF_FFFFL;
            }
            if (imageWindow.containsPage(address, 4)) {
                return (int) UNSAFE.getInt(imageWindow.address + imageWindow.index(address)) & 0xFFFF_FFFFL;
            }
            if (mmapWindow.containsPage(address, 4)) {
                return (int) UNSAFE.getInt(mmapWindow.address + mmapWindow.index(address)) & 0xFFFF_FFFFL;
            }
            return read32Slow(address);
        }

        @Override
        public void write32(long address, long value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                    : stackWindow.writablePage(address, 4)) {
                UNSAFE.putInt(stackWindow.address + stackWindow.index(address), (int) value);
            } else if (imageWindow.writablePage(address, 4)) {
                UNSAFE.putInt(imageWindow.address + imageWindow.index(address), (int) value);
            } else if (mmapWindow.writablePage(address, 4)) {
                UNSAFE.putInt(mmapWindow.address + mmapWindow.index(address), (int) value);
            } else {
                write32Slow(address, value);
            }
        }

        @Override
        public long read64(long address) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.containsPage(address, 8)) {
                return (long) UNSAFE.getLong(stackWindow.address + stackWindow.index(address));
            }
            if (imageWindow.containsPage(address, 8)) {
                return (long) UNSAFE.getLong(imageWindow.address + imageWindow.index(address));
            }
            if (mmapWindow.containsPage(address, 8)) {
                return (long) UNSAFE.getLong(mmapWindow.address + mmapWindow.index(address));
            }
            return read64Slow(address);
        }

        @Override
        public void write64(long address, long value) {
            if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                    : stackWindow.writablePage(address, 8)) {
                UNSAFE.putLong(stackWindow.address + stackWindow.index(address), value);
            } else if (imageWindow.writablePage(address, 8)) {
                UNSAFE.putLong(imageWindow.address + imageWindow.index(address), value);
            } else if (mmapWindow.writablePage(address, 8)) {
                UNSAFE.putLong(mmapWindow.address + mmapWindow.index(address), value);
            } else {
                write64Slow(address, value);
            }
        }

        @Override
        public int read16BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                        : stackWindow.containsPage(address, 2)) {
                    return (short) Short.reverseBytes(UNSAFE.getShort(stackWindow.address + stackWindow.index(address))) & 0xFFFF;
                }
                if (imageWindow.containsPage(address, 2)) {
                    return (short) Short.reverseBytes(UNSAFE.getShort(imageWindow.address + imageWindow.index(address))) & 0xFFFF;
                }
                if (mmapWindow.containsPage(address, 2)) {
                    return (short) Short.reverseBytes(UNSAFE.getShort(mmapWindow.address + mmapWindow.index(address))) & 0xFFFF;
                }
            }
            return read16BESlow(address);
        }

        @Override
        public void write16BE(long address, int value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 2) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 2)
                        : stackWindow.writablePage(address, 2)) {
                    UNSAFE.putShort(stackWindow.address + stackWindow.index(address), Short.reverseBytes((short) value));
                    return;
                }
                if (imageWindow.writablePage(address, 2)) {
                    UNSAFE.putShort(imageWindow.address + imageWindow.index(address), Short.reverseBytes((short) value));
                    return;
                }
                if (mmapWindow.writablePage(address, 2)) {
                    UNSAFE.putShort(mmapWindow.address + mmapWindow.index(address), Short.reverseBytes((short) value));
                    return;
                }
            }
            write16BESlow(address, value);
        }

        @Override
        public long read32BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                        : stackWindow.containsPage(address, 4)) {
                    return (int) Integer.reverseBytes(UNSAFE.getInt(stackWindow.address + stackWindow.index(address))) & 0xFFFF_FFFFL;
                }
                if (imageWindow.containsPage(address, 4)) {
                    return (int) Integer.reverseBytes(UNSAFE.getInt(imageWindow.address + imageWindow.index(address))) & 0xFFFF_FFFFL;
                }
                if (mmapWindow.containsPage(address, 4)) {
                    return (int) Integer.reverseBytes(UNSAFE.getInt(mmapWindow.address + mmapWindow.index(address))) & 0xFFFF_FFFFL;
                }
            }
            return read32BESlow(address);
        }

        @Override
        public void write32BE(long address, long value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 4) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 4)
                        : stackWindow.writablePage(address, 4)) {
                    UNSAFE.putInt(stackWindow.address + stackWindow.index(address), Integer.reverseBytes((int) value));
                    return;
                }
                if (imageWindow.writablePage(address, 4)) {
                    UNSAFE.putInt(imageWindow.address + imageWindow.index(address), Integer.reverseBytes((int) value));
                    return;
                }
                if (mmapWindow.writablePage(address, 4)) {
                    UNSAFE.putInt(mmapWindow.address + mmapWindow.index(address), Integer.reverseBytes((int) value));
                    return;
                }
            }
            write32BESlow(address, value);
        }

        @Override
        public long read64BE(long address) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                        : stackWindow.containsPage(address, 8)) {
                    return (long) Long.reverseBytes(UNSAFE.getLong(stackWindow.address + stackWindow.index(address)));
                }
                if (imageWindow.containsPage(address, 8)) {
                    return (long) Long.reverseBytes(UNSAFE.getLong(imageWindow.address + imageWindow.index(address)));
                }
                if (mmapWindow.containsPage(address, 8)) {
                    return (long) Long.reverseBytes(UNSAFE.getLong(mmapWindow.address + mmapWindow.index(address)));
                }
            }
            return read64BESlow(address);
        }

        @Override
        public void write64BE(long address, long value) {
            if ((address & PAGE_MASK) <= PAGE_SIZE - 8) {
                if (stackWindow.dense ? stackWindow.containsAll(address, 8)
                        : stackWindow.writablePage(address, 8)) {
                    UNSAFE.putLong(stackWindow.address + stackWindow.index(address), Long.reverseBytes(value));
                    return;
                }
                if (imageWindow.writablePage(address, 8)) {
                    UNSAFE.putLong(imageWindow.address + imageWindow.index(address), Long.reverseBytes(value));
                    return;
                }
                if (mmapWindow.writablePage(address, 8)) {
                    UNSAFE.putLong(mmapWindow.address + mmapWindow.index(address), Long.reverseBytes(value));
                    return;
                }
            }
            write64BESlow(address, value);
        }

    }
}
