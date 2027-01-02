/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.sys;

import com.cpucompat.Arch;
import com.cpucompat.memory.GuestMemoryLimitException;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * A small Linux user-mode system call layer. Each architecture maps its
 * system call numbers to the same operations: read, write, close, brk,
 * anonymous mmap, munmap and exit.
 */
public final class SyscallHandler {
    public static final long ENOSYS = 38;
    public static final long EINVAL = 22;
    public static final long EBADF = 9;
    public static final long ENOENT = 2;
    public static final long ENOTDIR = 20;
    public static final long EIO = 5;
    public static final long EFAULT = 14;
    public static final long ENOMEM = 12;

    private static final long STACK_TOP = 0x7FFF_FFF0_0000L;
    private static final long STACK_TOP_32 = 0x7FFF_0000L;
    private static final long MMAP_BASE = 0x7000_0000_0000L;
    private static final long MMAP_BASE_32 = 0x4000_0000L;
    private static final long MAP_FIXED = 0x10;
    private static final long MAP_ANONYMOUS = 0x20;
    private static final long MAP_ANONYMOUS_DARWIN = 0x1000;
    private static final long PROT_EXEC = 4;
    private static final int MAX_ERRNO = 4095;

    /** Size of the initial stack mapped below {@link #stackTop(int)}. */
    /** Range after the first mapping that gets fast access. */
    private static final long MMAP_WINDOW_SIZE = 32L << 20;
    public static final long STACK_SIZE = 8L * 1024 * 1024;

    private final Memory memory;
    private final InputStream in;
    private final OutputStream out;
    private final OutputStream err;
    private final PrintStream traceOut;
    private final boolean trace;
    private final long brkStart;
    private long brkCurrent;
    private long mmapNext;
    private final long mmapStart;
    private final int addressBits;
    private final boolean darwin;
    private boolean halted;
    private int exitCode;
    private String rootPrefix = "";
    private ThreadPointer threadPointer;
    private final Map<Integer, FileHandle> files = new HashMap<>();
    private int nextFd = 3;
    private final long pid = 1234;
    private final long tid = 1234;

    public SyscallHandler(Memory memory, long initialBrk, InputStream in, OutputStream out,
                          OutputStream err, boolean trace) {
        this(memory, initialBrk, in, out, err, trace, 64);
    }

    public SyscallHandler(Memory memory, long initialBrk, InputStream in, OutputStream out,
                          OutputStream err, boolean trace, int addressBits) {
        this(memory, initialBrk, in, out, err, trace, addressBits, false);
    }

    public SyscallHandler(Memory memory, long initialBrk, InputStream in, OutputStream out,
                          OutputStream err, boolean trace, int addressBits, boolean darwin) {
        this.memory = memory;
        this.brkStart = Memory.alignUp(Math.max(0, initialBrk));
        this.brkCurrent = brkStart;
        this.in = in == null ? InputStream.nullInputStream() : in;
        this.out = out == null ? OutputStream.nullOutputStream() : out;
        this.err = err == null ? OutputStream.nullOutputStream() : err;
        this.trace = trace;
        this.traceOut = trace ? new PrintStream(this.err, true) : null;
        this.addressBits = addressBits;
        this.darwin = darwin;
        this.mmapStart = addressBits == 32 ? MMAP_BASE_32 : MMAP_BASE;
        this.mmapNext = mmapStart;
    }

    /** Handle to a regular file opened by the guest. */
    private static final class FileHandle {
        final byte[] data;
        long offset;

        FileHandle(byte[] data) {
            this.data = data;
        }
    }

    /** CPU state that can receive the guest thread pointer (TLS base). */
    public interface ThreadPointer {
        void setFsBase(long base);

        long fsBase();
    }

    public void setRootPrefix(String rootPrefix) {
        this.rootPrefix = rootPrefix == null ? "" : rootPrefix;
    }

    public void setThreadPointer(ThreadPointer threadPointer) {
        this.threadPointer = threadPointer;
    }

    /** Restores the initial process state so that the same handler can run again. */
    public void reset() {
        brkCurrent = brkStart;
        mmapNext = mmapStart;
        halted = false;
        exitCode = 0;
        files.clear();
        nextFd = 3;
    }

    public static long stackTop() {
        return STACK_TOP;
    }

    public static long stackTop(int addressBits) {
        if (addressBits == 16) {
            return 0xFFF0L;
        }
        return addressBits == 32 ? STACK_TOP_32 : STACK_TOP;
    }

    /** True when the guest uses Darwin system call conventions instead of Linux ones. */
    public boolean isDarwin() {
        return darwin;
    }

    /**
     * True when a {@link #dispatch} result is a negated errno value. Linux on
     * PowerPC and Darwin report errors in a flag with a positive errno, so
     * those CPUs convert the result.
     */
    public static boolean isError(long result) {
        return result < 0 && result >= -MAX_ERRNO;
    }

    public boolean isHalted() {
        return halted;
    }

    public int exitCode() {
        return exitCode;
    }

    public long brkCurrent() {
        return brkCurrent;
    }

    public long dispatch(Arch arch, long number, long... args) {
        if (trace) {
            traceOut.printf("[syscall] %-7s nr=%d a0=0x%x a1=0x%x a2=0x%x%n",
                    arch.name(), number, arg(args, 0), arg(args, 1), arg(args, 2));
        }
        int op = operation(arch, number);
        try {
            return switch (op) {
                case OP_READ -> read(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_WRITE -> write(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_CLOSE -> close(arg(args, 0));
                case OP_MMAP -> mmap(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3),
                        arg(args, 4), arg(args, 5));
                case OP_MUNMAP -> 0;
                case OP_BRK -> brk(arg(args, 0));
                case OP_OPEN -> open(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_OPENAT -> openat(arg(args, 0), arg(args, 1), arg(args, 2), arg(args, 3));
                case OP_FSTAT -> fstat(arg(args, 0), arg(args, 1));
                case OP_LSEEK -> lseek(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_MPROTECT -> mprotect(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_ARCH_PRCTL -> archPrctl(arg(args, 0), arg(args, 1));
                case OP_SET_TID_ADDRESS -> setTidAddress(arg(args, 0));
                case OP_GETRANDOM -> getRandom(arg(args, 0), arg(args, 1), arg(args, 2));
                case OP_UNAME -> uname(arg(args, 0));
                case OP_RSEQ -> -ENOSYS;
                case OP_SET_ROBUST_LIST -> 0;
                case OP_GETPID -> pid;
                case OP_GETTID -> tid;
                case OP_EXIT, OP_EXIT_GROUP -> {
                    exitCode = (int) (arg(args, 0) & 0xFF);
                    halted = true;
                    yield 0;
                }
                default -> -ENOSYS;
            };
        } catch (MemoryFault fault) {
            return -EFAULT;
        } catch (GuestMemoryLimitException limit) {
            return -ENOMEM;
        }
    }

    private static long arg(long[] args, int index) {
        return index < args.length ? args[index] : 0;
    }

    private static final int OP_UNKNOWN = 0;
    private static final int OP_READ = 1;
    private static final int OP_WRITE = 2;
    private static final int OP_CLOSE = 3;
    private static final int OP_MMAP = 4;
    private static final int OP_MUNMAP = 5;
    private static final int OP_BRK = 6;
    private static final int OP_EXIT = 7;
    private static final int OP_EXIT_GROUP = 8;
    private static final int OP_OPEN = 9;
    private static final int OP_OPENAT = 10;
    private static final int OP_FSTAT = 11;
    private static final int OP_LSEEK = 12;
    private static final int OP_MPROTECT = 13;
    private static final int OP_ARCH_PRCTL = 14;
    private static final int OP_SET_TID_ADDRESS = 15;
    private static final int OP_GETRANDOM = 16;
    private static final int OP_UNAME = 17;
    private static final int OP_RSEQ = 18;
    private static final int OP_SET_ROBUST_LIST = 19;
    private static final int OP_GETPID = 20;
    private static final int OP_GETTID = 21;

    private int operation(Arch arch, long number) {
        // Darwin's x86-64 ABI prefixes syscall numbers with 0x2000000.
        // arm64 uses the unprefixed BSD numbers.
        if (darwin && arch == Arch.X86_64 && (number & 0xFFFF_FFFF_FF00_0000L) == 0x2000000L) {
            number &= 0xFFFFL;
        }
        if (darwin) {
            return switch ((int) number) {
                case 1 -> OP_EXIT;
                case 3 -> OP_READ;
                case 4 -> OP_WRITE;
                case 6 -> OP_CLOSE;
                case 17 -> OP_BRK;
                case 73 -> OP_MUNMAP;
                case 197 -> OP_MMAP;
                default -> OP_UNKNOWN;
            };
        }
        if (arch == Arch.X86_64) {
            return switch ((int) number) {
                case 0 -> OP_READ;
                case 1 -> OP_WRITE;
                case 2 -> OP_OPEN;
                case 3 -> OP_CLOSE;
                case 5 -> OP_FSTAT;
                case 8 -> OP_LSEEK;
                case 9 -> OP_MMAP;
                case 10 -> OP_MPROTECT;
                case 11 -> OP_MUNMAP;
                case 12 -> OP_BRK;
                case 39 -> OP_GETPID;
                case 60 -> OP_EXIT;
                case 63 -> OP_UNAME;
                case 158 -> OP_ARCH_PRCTL;
                case 186 -> OP_GETTID;
                case 218 -> OP_SET_TID_ADDRESS;
                case 231 -> OP_EXIT_GROUP;
                case 257 -> OP_OPENAT;
                case 273 -> OP_SET_ROBUST_LIST;
                case 318 -> OP_GETRANDOM;
                case 334 -> OP_RSEQ;
                default -> OP_UNKNOWN;
            };
        }
        if (arch == Arch.X86_32 || arch == Arch.X86_16) {
            return switch ((int) number) {
                case 1 -> OP_EXIT;
                case 3 -> OP_READ;
                case 4 -> OP_WRITE;
                case 5 -> OP_OPEN;
                case 6 -> OP_CLOSE;
                case 19 -> OP_LSEEK;
                case 20 -> OP_GETPID;
                case 45 -> OP_BRK;
                case 91 -> OP_MUNMAP;
                case 108 -> OP_FSTAT;
                case 122 -> OP_UNAME;
                case 125 -> OP_MPROTECT;
                case 192 -> OP_MMAP;
                case 224 -> OP_GETTID;
                case 252 -> OP_EXIT_GROUP;
                case 258 -> OP_SET_TID_ADDRESS;
                case 311 -> OP_SET_ROBUST_LIST;
                case 355 -> OP_GETRANDOM;
                case 386 -> OP_RSEQ;
                default -> OP_UNKNOWN;
            };
        }
        if (arch == Arch.ARM32 || arch == Arch.PI32V2) {
            return switch ((int) number) {
                case 1 -> OP_EXIT;
                case 3 -> OP_READ;
                case 4 -> OP_WRITE;
                case 6 -> OP_CLOSE;
                case 45 -> OP_BRK;
                case 91 -> OP_MUNMAP;
                case 192 -> OP_MMAP;
                case 248 -> OP_EXIT_GROUP;
                default -> OP_UNKNOWN;
            };
        }
        if (arch == Arch.PPC32 || arch == Arch.PPC64_BE || arch == Arch.PPC64_LE) {
            return switch ((int) number) {
                case 1 -> OP_EXIT;
                case 3 -> OP_READ;
                case 4 -> OP_WRITE;
                case 6 -> OP_CLOSE;
                case 45 -> OP_BRK;
                case 90 -> OP_MMAP;
                case 91 -> OP_MUNMAP;
                case 192 -> arch == Arch.PPC32 ? OP_MMAP : OP_UNKNOWN; // mmap2 is 32-bit only
                case 234 -> OP_EXIT_GROUP;
                default -> OP_UNKNOWN;
            };
        }
        // AArch64, RISC-V, Xtensa, FDS and RDNA 4 share the Linux asm-generic numbering.
        return switch ((int) number) {
            case 56 -> OP_OPENAT;
            case 57 -> OP_CLOSE;
            case 62 -> OP_LSEEK;
            case 63 -> OP_READ;
            case 64 -> OP_WRITE;
            case 79 -> OP_FSTAT; // newfstatat
            case 80 -> OP_FSTAT;
            case 93 -> OP_EXIT;
            case 94 -> OP_EXIT_GROUP;
            case 96 -> OP_SET_TID_ADDRESS;
            case 99 -> OP_SET_ROBUST_LIST;
            case 160 -> OP_UNAME;
            case 172 -> OP_GETPID;
            case 178 -> OP_GETTID;
            case 214 -> OP_BRK;
            case 215 -> OP_MUNMAP;
            case 222 -> OP_MMAP;
            case 226 -> OP_MPROTECT;
            case 278 -> OP_GETRANDOM;
            case 293 -> OP_RSEQ;
            default -> OP_UNKNOWN;
        };
    }

    private long read(long fd, long buffer, long count) {
        if (fd == 0) {
            if (count < 0) {
                return -EINVAL;
            }
            if (count == 0) {
                return 0;
            }
            int wanted = (int) Math.min(count, 1 << 20);
            byte[] data = new byte[wanted];
            try {
                int n = in.read(data, 0, wanted);
                if (n <= 0) {
                    return 0;
                }
                memory.writeBytes(buffer, data, 0, n);
                return n;
            } catch (IOException e) {
                return -EIO;
            }
        }
        if (fd < 3) {
            return -EBADF;
        }
        FileHandle handle = files.get((int) fd);
        if (handle == null) {
            return -EBADF;
        }
        if (count < 0) {
            return -EINVAL;
        }
        if (count == 0) {
            return 0;
        }
        long remaining = handle.data.length - handle.offset;
        if (remaining <= 0) {
            return 0;
        }
        int wanted = (int) Math.min(count, Math.min(remaining, 1 << 20));
        memory.writeBytes(buffer, handle.data, (int) handle.offset, wanted);
        handle.offset += wanted;
        return wanted;
    }

    private long write(long fd, long buffer, long count) {
        OutputStream stream;
        if (fd == 1) {
            stream = out;
        } else if (fd == 2) {
            stream = err;
        } else {
            return -EBADF;
        }
        if (count < 0) {
            return -EINVAL;
        }
        long remaining = count;
        long address = buffer;
        byte[] chunk = new byte[(int) Math.min(count, 64 * 1024)];
        try {
            while (remaining > 0) {
                int n = (int) Math.min(remaining, chunk.length);
                memory.readBytes(address, chunk, 0, n);
                stream.write(chunk, 0, n);
                address += n;
                remaining -= n;
            }
            stream.flush();
            return count;
        } catch (IOException e) {
            return -EIO;
        }
    }

    private long close(long fd) {
        if (fd >= 0 && fd <= 2) {
            return 0;
        }
        if (fd < 3) {
            return -EBADF;
        }
        if (files.remove((int) fd) == null) {
            return -EBADF;
        }
        return 0;
    }

    private long mmap(long addr, long length, long prot, long flags, long fd, long offset) {
        if (length <= 0) {
            return -EINVAL;
        }
        boolean anonymous = (flags & (darwin ? MAP_ANONYMOUS_DARWIN : MAP_ANONYMOUS)) != 0;
        if (!anonymous) {
            return -ENOSYS; // file-backed mappings are not supported
        }
        long size = Memory.alignUp(length);
        if (size < 0 || size > Memory.MAX_MAPPED_BYTES) {
            return -ENOMEM;
        }
        long limit = mappingLimit();
        long base;
        if ((flags & MAP_FIXED) != 0) {
            base = addr;
            if ((base & Memory.PAGE_MASK) != 0) {
                return -EINVAL;
            }
            long top = addressBits == 64 ? Long.MAX_VALUE : 1L << addressBits;
            if (base < 0 || size > top - base) {
                return -ENOMEM;
            }
        } else {
            base = mmapNext;
            for (long page = base; page < base + size; page += Memory.PAGE_SIZE) {
                if (size > limit - base) {
                    return -ENOMEM;
                }
                if (memory.isMapped(page)) { // skip the program image and fixed mappings
                    base = page + Memory.PAGE_SIZE;
                }
            }
        }
        memory.optimizeMappings(base, base + Math.max(MMAP_WINDOW_SIZE, size));
        memory.mapRegion(base, size);
        memory.zero(base, size); // MAP_FIXED may replace existing contents
        if ((prot & PROT_EXEC) != 0) {
            memory.markExecutable(base, size);
        }
        if ((flags & MAP_FIXED) == 0) {
            mmapNext = base + size + Memory.PAGE_SIZE; // guard page between mappings
        }
        return base;
    }

    /** First address that automatic mappings and the heap may not reach. */
    private long mappingLimit() {
        // 16-bit guests share 64 KiB with their stack, so only its last page is reserved.
        return addressBits == 16 ? 0x1_0000 - Memory.PAGE_SIZE : stackTop(addressBits) - STACK_SIZE;
    }

    private long brk(long addr) {
        long limit = mappingLimit();
        long mmapBase = addressBits == 32 ? MMAP_BASE_32 : MMAP_BASE;
        if (brkStart <= mmapBase) {
            limit = Math.min(limit, mmapBase);
        }
        if (addr < brkStart || addr > limit) {
            return brkCurrent;
        }
        if (addr > brkCurrent) {
            try {
                memory.mapRegion(brkCurrent, addr - brkCurrent);
            } catch (GuestMemoryLimitException e) {
                return brkCurrent; // Linux reports failure by leaving the break unchanged
            }
            memory.zero(brkCurrent, addr - brkCurrent); // the heap may have shrunk before
        }
        brkCurrent = addr;
        return brkCurrent;
    }

    private Path resolvePath(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        if (path.startsWith("/")) {
            if (!rootPrefix.isEmpty()) {
                Path candidate = Path.of(rootPrefix, path.substring(1));
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            Path direct = Path.of(path);
            if (Files.isRegularFile(direct)) {
                return direct;
            }
            return Path.of(rootPrefix.isEmpty() ? path : rootPrefix + path);
        }
        return Path.of(path);
    }

    private long open(long pathAddress, long flags, long mode) {
        String path = readPath(pathAddress);
        if (path == null) {
            return -EFAULT;
        }
        Path resolved = resolvePath(path);
        if (resolved == null || !Files.isRegularFile(resolved)) {
            return -ENOENT;
        }
        try {
            byte[] data = Files.readAllBytes(resolved);
            int fd = nextFd++;
            files.put(fd, new FileHandle(data));
            return fd;
        } catch (IOException e) {
            return -EIO;
        }
    }

    private long openat(long dirfd, long pathAddress, long flags, long mode) {
        // Only AT_FDCWD is supported; relative descriptors are not.
        if (dirfd != -100L) {
            return -ENOSYS;
        }
        return open(pathAddress, flags, mode);
    }

    private String readPath(long address) {
        if (address == 0) {
            return null;
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4096; i++) {
                byte b = (byte) memory.read8(address + i);
                if (b == 0) {
                    return sb.toString();
                }
                sb.append((char) (b & 0xFF));
            }
            return null;
        } catch (MemoryFault fault) {
            return null;
        }
    }

    private long fstat(long fd, long address) {
        long size = 0;
        if (fd >= 3) {
            FileHandle handle = files.get((int) fd);
            if (handle == null) {
                return -EBADF;
            }
            size = handle.data.length;
        } else if (fd < 0 || fd > 2) {
            return -EBADF;
        }
        try {
            // struct stat: st_size at offset 48 (x86-64). Zero the rest.
            for (int i = 0; i < 144; i++) {
                memory.write8(address + i, 0);
            }
            // st_mode: regular file
            memory.write32(address + 24, 0x81A4);
            memory.write64(address + 48, size);
            return 0;
        } catch (MemoryFault fault) {
            return -EFAULT;
        }
    }

    private long lseek(long fd, long offset, long whence) {
        if (fd < 3) {
            return -EBADF; // not supported on std streams
        }
        FileHandle handle = files.get((int) fd);
        if (handle == null) {
            return -EBADF;
        }
        long base = 0;
        if (whence == 1) {
            base = handle.offset;
        } else if (whence == 2) {
            base = handle.data.length;
        } else if (whence != 0) {
            return -EINVAL;
        }
        long next = base + offset;
        if (next < 0 || next > handle.data.length) {
            return -EINVAL;
        }
        handle.offset = next;
        return next;
    }

    private long mprotect(long addr, long length, long prot) {
        if (length <= 0) {
            return -EINVAL;
        }
        if ((prot & 4) != 0) {
            try {
                memory.markExecutable(addr, length);
            } catch (RuntimeException ignored) {
                // Best effort.
            }
        }
        return 0;
    }

    private long archPrctl(long code, long addr) {
        if (threadPointer == null) {
            return -ENOSYS;
        }
        if (code == 0x1002L) { // ARCH_SET_FS
            threadPointer.setFsBase(addr);
            return 0;
        }
        if (code == 0x1003L) { // ARCH_GET_FS
            try {
                memory.write64(addr, threadPointer.fsBase());
            } catch (MemoryFault fault) {
                return -EFAULT;
            }
            return 0;
        }
        if (code == 0x1001L) { // ARCH_SET_GS
            return 0;
        }
        if (code == 0x1004L) { // ARCH_GET_GS
            try {
                memory.write64(addr, 0);
            } catch (MemoryFault fault) {
                return -EFAULT;
            }
            return 0;
        }
        return -EINVAL;
    }

    private long setTidAddress(long addr) {
        if (addr != 0) {
            try {
                memory.write32(addr, (int) tid);
            } catch (MemoryFault fault) {
                return -EFAULT;
            }
        }
        return tid;
    }

    private long getRandom(long buf, long len, long flags) {
        if (len < 0) {
            return -EINVAL;
        }
        int wanted = (int) Math.min(len, 1 << 20);
        byte[] data = new byte[wanted];
        java.util.concurrent.ThreadLocalRandom.current().nextBytes(data);
        try {
            memory.writeBytes(buf, data, 0, wanted);
        } catch (MemoryFault fault) {
            return -EFAULT;
        }
        return wanted;
    }

    private long uname(long buf) {
        // struct utsname, each field 65 bytes.
        String[] fields = {"Linux", "localhost", "6.1.0", "#1", "x86_64", "(none)"};
        try {
            long p = buf;
            for (String field : fields) {
                byte[] bytes = field.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (int i = 0; i < 65; i++) {
                    memory.write8(p + i, i < bytes.length ? bytes[i] : 0);
                }
                p += 65;
            }
        } catch (MemoryFault fault) {
            return -EFAULT;
        }
        return 0;
    }
}

