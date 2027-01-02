/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.sys;

import com.cpucompat.Arch;
import com.cpucompat.memory.GuestMemoryLimitException;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import java.io.IOException;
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

    /** Restores the initial process state so that the same handler can run again. */
    public void reset() {
        brkCurrent = brkStart;
        mmapNext = mmapStart;
        halted = false;
        exitCode = 0;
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
                case 3 -> OP_CLOSE;
                case 9 -> OP_MMAP;
                case 11 -> OP_MUNMAP;
                case 12 -> OP_BRK;
                case 60 -> OP_EXIT;
                case 231 -> OP_EXIT_GROUP;
                default -> OP_UNKNOWN;
            };
        }
        if (arch == Arch.X86_32 || arch == Arch.X86_16) {
            return switch ((int) number) {
                case 1 -> OP_EXIT;
                case 3 -> OP_READ;
                case 4 -> OP_WRITE;
                case 6 -> OP_CLOSE;
                case 45 -> OP_BRK;
                case 91 -> OP_MUNMAP;
                case 192 -> OP_MMAP;
                case 252 -> OP_EXIT_GROUP;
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
            case 57 -> OP_CLOSE;
            case 63 -> OP_READ;
            case 64 -> OP_WRITE;
            case 93 -> OP_EXIT;
            case 94 -> OP_EXIT_GROUP;
            case 214 -> OP_BRK;
            case 215 -> OP_MUNMAP;
            case 222 -> OP_MMAP;
            default -> OP_UNKNOWN;
        };
    }

    private long read(long fd, long buffer, long count) {
        if (fd != 0) {
            return -EBADF;
        }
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
        return fd >= 0 && fd <= 2 ? 0 : -EBADF;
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
}
