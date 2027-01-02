/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.cpucompat.cpu.AbstractCpu;
import com.cpucompat.cpu.CpuException;
import com.cpucompat.cpu.aarch64.AArch64Cpu;
import com.cpucompat.cpu.fds.FdsCpu;
import com.cpucompat.cpu.arm.ArmCpu;
import com.cpucompat.Arch;
import com.cpucompat.cpu.pi32v2.Pi32V2Cpu;
import com.cpucompat.cpu.ppc.PowerPc64Cpu;
import com.cpucompat.cpu.ppc.PowerPcCpu;
import com.cpucompat.cpu.rdna4.Rdna4Cpu;
import com.cpucompat.cpu.riscv.Riscv128Cpu;
import com.cpucompat.cpu.riscv.Riscv32Cpu;
import com.cpucompat.cpu.riscv.RiscvCpu;
import com.cpucompat.cpu.x86.X86Cpu;
import com.cpucompat.cpu.x86.X86_16Cpu;
import com.cpucompat.cpu.xtensa.XtensaCpu;
import com.cpucompat.elf.ElfLoader;
import com.cpucompat.elf.LoadedElf;
import com.cpucompat.elf.MachOLoader;
import com.cpucompat.elf.RawImageLoader;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import com.cpucompat.sys.SyscallHandler;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.TruffleLanguage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.graalvm.options.OptionValues;

/** One guest process: memory, initial stack, CPU and system calls. */
public final class CpuContext {
    /** Heap bytes after the program image that get fast access. */
    private static final long HEAP_RESERVE = 16L << 20;

    private final CpuLanguage language;
    private final TruffleLanguage.Env env;
    /** Prepared guest state of the last program, reused for warm-up runs. */
    private Machine machine;

    CpuContext(CpuLanguage language, TruffleLanguage.Env env) {
        this.language = language;
        this.env = env;
    }

    /** Guest memory, CPU and system calls that can be reset for another run. */
    private static final class Machine {
        final byte[] image;
        final Memory memory;
        final SyscallHandler syscalls;
        final AbstractCpu cpu;

        Machine(byte[] image, Memory memory, SyscallHandler syscalls, AbstractCpu cpu) {
            this.image = image;
            this.memory = memory;
            this.syscalls = syscalls;
            this.cpu = cpu;
        }

        boolean sameImage(byte[] other) {
            return image == other || java.util.Arrays.equals(image, other);
        }
    }

    @TruffleBoundary
    public int runProgram(byte[] image) {
        Machine reused = machine;
        if (reused != null && reused.cpu.supportsRegions() && reused.sameImage(image)) {
            return runAgain(reused, image);
        }
        return runFresh(image);
    }

    private int runFresh(byte[] image) {
        Memory memory = new Memory();
        LoadedElf elf = load(image, memory);

        OptionValues options = env.getOptions();
        long maxSteps = options.get(CpuLanguage.MaxSteps);
        boolean trace = options.get(CpuLanguage.Trace);
        long stackPointer = prepareProcess(memory, elf, options.get(CpuLanguage.GuestEnv));

        // RDNA 4 system call registers hold 32 bits; FDS has a fixed 16-bit memory map.
        int syscallBits = switch (elf.arch()) {
            case RDNA4 -> 32;
            case FDS -> 16;
            default -> elf.arch().addressBits();
        };
        SyscallHandler syscalls = new SyscallHandler(memory, elf.imageEnd(), env.in(), env.out(),
                env.err(), trace, syscallBits, elf.darwin());
        AbstractCpu cpu = switch (elf.arch()) {
            case X86_64 -> new X86Cpu(memory, syscalls, false);
            case X86_32 -> new X86Cpu(memory, syscalls, true);
            case AARCH64 -> new AArch64Cpu(memory, syscalls);
            case ARM32 -> new ArmCpu(memory, syscalls);
            case RISCV64 -> new RiscvCpu(memory, syscalls);
            case RISCV32 -> new Riscv32Cpu(memory, syscalls);
            case RISCV128 -> new Riscv128Cpu(memory, syscalls);
            case PPC32 -> new PowerPcCpu(memory, syscalls);
            case PPC64_BE -> new PowerPc64Cpu(memory, syscalls, false);
            case PPC64_LE -> new PowerPc64Cpu(memory, syscalls, true);
            case X86_16 -> new X86_16Cpu(memory, syscalls);
            case XTENSA -> new XtensaCpu(memory, syscalls);
            case PI32V2 -> new Pi32V2Cpu(memory, syscalls);
            case RDNA4 -> new Rdna4Cpu(memory, syscalls);
            case FDS -> new FdsCpu(memory, syscalls);
        };
        cpu.init(elf.entry(), stackPointer);
        if (useRegions(options.get(CpuLanguage.Regions), cpu)) {
            cpu.setRegions(new Regions(language, cpu, memory, options.get(CpuLanguage.RegionThreshold),
                    !canCompile()));
        }
        if (cpu.supportsRegions()) {
            machine = new Machine(image, memory, syscalls, cpu);
        }
        return runCpu(cpu, elf, maxSteps);
    }

    /** Clears the guest state of the previous run and runs the same program again. */
    private int runAgain(Machine reused, byte[] image) {
        Memory memory = reused.memory;
        memory.reset();
        LoadedElf elf = load(image, memory);
        OptionValues options = env.getOptions();
        long maxSteps = options.get(CpuLanguage.MaxSteps);
        long stackPointer = prepareProcess(memory, elf, options.get(CpuLanguage.GuestEnv));
        reused.syscalls.reset();
        reused.cpu.init(elf.entry(), stackPointer);
        return runCpu(reused.cpu, elf, maxSteps);
    }

    /** Loads the image into guest memory and marks its executable segments. */
    private static LoadedElf load(byte[] image, Memory memory) {
        LoadedElf elf;
        if (RawImageLoader.isX86_16(image)) {
            long entry = RawImageLoader.loadX86_16(image, memory);
            elf = new LoadedElf(Arch.X86_16, entry, 0, 0, RawImageLoader.MEMORY_TOP,
                    java.util.List.of());
        } else if (RawImageLoader.isRdna4(image)) {
            RawImageLoader.RawImage loaded = RawImageLoader.loadRdna4(image, memory);
            elf = new LoadedElf(Arch.RDNA4, loaded.entry(), 0, loaded.loadAddress(),
                    loaded.loadAddress() + loaded.size(), java.util.List.of());
        } else if (RawImageLoader.isFds(image)) {
            RawImageLoader.RawImage loaded = RawImageLoader.loadFds(image, memory);
            elf = new LoadedElf(Arch.FDS, loaded.entry(), 0, loaded.loadAddress(),
                    loaded.loadAddress() + loaded.size(), java.util.List.of());
        } else if (MachOLoader.isMachO(image)) {
            elf = MachOLoader.load(image, memory);
        } else {
            elf = ElfLoader.load(image, memory);
        }
        for (LoadedElf.Segment segment : elf.segments()) {
            if ((segment.flags() & 1) != 0) {
                memory.markExecutable(segment.address(), segment.memorySize());
            }
        }
        return elf;
    }

    /** Maps the stack, optimizes memory storage and builds the initial stack. */
    private long prepareProcess(Memory memory, LoadedElf elf, String encodedEnv) {
        int addressBits = elf.arch().addressBits();
        long stackTop = SyscallHandler.stackTop(addressBits);
        if (elf.arch() != Arch.X86_16 && elf.arch() != Arch.FDS) {
            memory.mapRegion(stackTop - SyscallHandler.STACK_SIZE, SyscallHandler.STACK_SIZE);
            memory.optimizeStack(stackTop - SyscallHandler.STACK_SIZE, stackTop);
        }
        long imageStart = Long.MAX_VALUE;
        for (LoadedElf.Segment segment : elf.segments()) {
            imageStart = Math.min(imageStart, segment.address());
        }
        if (imageStart < elf.imageEnd()) {
            memory.optimizeImage(imageStart, elf.imageEnd(), HEAP_RESERVE);
        }
        String[] environment = encodedEnv == null || encodedEnv.isEmpty()
                ? new String[0]
                : new String(Base64.getDecoder().decode(encodedEnv), StandardCharsets.UTF_8).split("\u0000");
        return elf.arch() == Arch.FDS ? 0 : buildInitialStack(memory, stackTop, elf.entry(), addressBits,
                elf.arch().littleEndian(), environment);
    }

    private int runCpu(AbstractCpu cpu, LoadedElf elf, long maxSteps) {
        try {
            long steps = cpu.run(maxSteps);
            if (steps < 0) {
                String message = "cpucompat: instruction limit reached (" + maxSteps
                        + ") at pc 0x" + Long.toHexString(cpu.pc()) + "\n";
                try {
                    env.err().write(message.getBytes(StandardCharsets.UTF_8));
                    env.err().flush();
                } catch (IOException ignored) {
                    // Nothing more can be reported if stderr is closed.
                }
                return 124;
            }
        } catch (MemoryFault fault) {
            throw new CpuException("memory fault at pc 0x" + Long.toHexString(cpu.pc())
                    + " (" + elf.arch().displayName() + "): " + fault.getMessage(), fault);
        }
        return cpu.exitCode();
    }

    /** True if the Truffle runtime compiles; the fallback runtime only interprets. */
    private static boolean canCompile() {
        return !"Interpreted".equals(Truffle.getRuntime().getName());
    }

    private static boolean useRegions(CpuLanguage.RegionMode mode, AbstractCpu cpu) {
        return cpu.supportsRegions() && switch (mode) {
            case AUTO -> canCompile();
            case TRUE -> true;
            case FALSE -> false;
        };
    }

    private long buildInitialStack(Memory memory, long stackTop, long entry, int addressBits,
                                   boolean littleEndian, String[] environment) {
        String[] arguments = env.getApplicationArguments();
        if (arguments == null || arguments.length == 0) {
            arguments = new String[]{"program"};
        }
        int wordSize = addressBits == 16 ? 2 : addressBits == 32 ? 4 : 8;
        long[] argv = new long[arguments.length];
        long[] envp = new long[environment.length];
        long cursor = stackTop;
        for (int i = 0; i < arguments.length; i++) {
            byte[] bytes = arguments[i].getBytes(StandardCharsets.UTF_8);
            cursor -= bytes.length + 1;
            memory.writeBytes(cursor, bytes);
            memory.write8(cursor + bytes.length, 0);
            argv[i] = cursor;
        }
        for (int i = 0; i < environment.length; i++) {
            byte[] bytes = environment[i].getBytes(StandardCharsets.UTF_8);
            cursor -= bytes.length + 1;
            memory.writeBytes(cursor, bytes);
            memory.write8(cursor + bytes.length, 0);
            envp[i] = cursor;
        }
        // argc, argv[argc] = NULL, envp[envc] = NULL, three auxv pairs (pagesz, entry, null).
        int words = 1 + arguments.length + 1 + environment.length + 1 + 6;
        long sp = (cursor - (long) wordSize * words) & ~15L;
        long p = sp;
        writeWord(memory, p, arguments.length, wordSize, littleEndian);
        p += wordSize;
        for (long address : argv) {
            writeWord(memory, p, address, wordSize, littleEndian);
            p += wordSize;
        }
        writeWord(memory, p, 0, wordSize, littleEndian); // argv terminator
        p += wordSize;
        for (long address : envp) {
            writeWord(memory, p, address, wordSize, littleEndian);
            p += wordSize;
        }
        writeWord(memory, p, 0, wordSize, littleEndian); // envp terminator
        p += wordSize;
        writeWord(memory, p, 6, wordSize, littleEndian); // AT_PAGESZ
        writeWord(memory, p + wordSize, Memory.PAGE_SIZE, wordSize, littleEndian);
        writeWord(memory, p + 2L * wordSize, 9, wordSize, littleEndian); // AT_ENTRY
        writeWord(memory, p + 3L * wordSize, entry, wordSize, littleEndian);
        writeWord(memory, p + 4L * wordSize, 0, wordSize, littleEndian); // AT_NULL
        writeWord(memory, p + 5L * wordSize, 0, wordSize, littleEndian);
        return sp;
    }

    private static void writeWord(Memory memory, long address, long value, int wordSize,
                                  boolean littleEndian) {
        if (wordSize == 2) {
            if (littleEndian) {
                memory.write16(address, (int) value);
            } else {
                memory.write16BE(address, (int) value);
            }
        } else if (wordSize == 4) {
            if (littleEndian) {
                memory.write32(address, value);
            } else {
                memory.write32BE(address, value);
            }
        } else if (littleEndian) {
            memory.write64(address, value);
        } else {
            memory.write64BE(address, value);
        }
    }

}
