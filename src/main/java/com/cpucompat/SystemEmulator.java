/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import com.cpucompat.cpu.riscv.RiscvSystemCpu;
import com.cpucompat.elf.ElfLoader;
import com.cpucompat.elf.LoadedElf;
import com.cpucompat.memory.Memory;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;

public final class SystemEmulator {
    private SystemEmulator() {}

    public static int run(String[] args, PrintStream out, PrintStream err) {
        String kernel = null;
        String bios = null;
        String dtbPath = null;
        String initrdPath = null;
        String append = "console=ttyS0";
        long memMB = 256;
        long maxSteps = 0;
        boolean safeMemory = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--safe-memory")) { safeMemory = true; }
            else if (a.equals("-kernel")) { kernel = args[++i]; }
            else if (a.equals("-bios")) { bios = args[++i]; }
            else if (a.equals("-dtb")) { dtbPath = args[++i]; }
            else if (a.equals("-initrd")) { initrdPath = args[++i]; }
            else if (a.equals("-append")) { append = args[++i]; }
            else if (a.equals("-m")) { memMB = Long.parseLong(args[++i]); }
            else if (a.equals("--max-steps")) { maxSteps = Long.parseLong(args[++i]); }
            else if (a.equals("-nographic") || a.equals("--system")) { /* default */ }
            else if (a.startsWith("-")) { /* ignore */ if (i+1 < args.length && !args[i+1].startsWith("-")) i++; }
            else { if (kernel == null) kernel = a; }
        }
        if (kernel == null) {
            err.println("cpucompat: -kernel required for system mode");
            return 2;
        }
        try {
            return runSystem(kernel, bios, dtbPath, initrdPath, append, memMB, maxSteps, out, err, safeMemory);
        } catch (Exception e) {
            err.println("cpucompat: " + e);
            return 1;
        }
    }

    private static int runSystem(String kernelPath, String biosPath, String dtbPath, String initrdPath,
                                String append, long memMB, long maxSteps, PrintStream out, PrintStream err,
                                boolean safeMemory) throws IOException {
        long memSize = memMB * 1024 * 1024;
        Memory memory = Memory.create(!safeMemory);
        try {
            long ramBase = 0x80000000L;
            memory.mapRegion(ramBase, memSize);

            // Load kernel
            byte[] kernelBytes = Files.readAllBytes(new File(kernelPath).toPath());
            long entry;
            boolean isElf = kernelBytes.length > 4 && kernelBytes[0]==0x7F && kernelBytes[1]=='E' && kernelBytes[2]=='L' && kernelBytes[3]=='F';
            if (isElf) {
                LoadedElf elf = ElfLoader.load(kernelBytes, memory);
                entry = elf.entry();
            } else {
                entry = 0x80200000L;
                // load raw at entry
                memory.writeBytes(entry, kernelBytes);
            }

            // The device tree goes near the top of RAM and the initrd right below it.
            long dtbAddr = ramBase + memSize - 0x200000;
            long initrdStart = 0, initrdEnd = 0;
            if (initrdPath != null) {
                byte[] initrd = Files.readAllBytes(new File(initrdPath).toPath());
                initrdStart = Memory.alignDown(dtbAddr - initrd.length);
                memory.writeBytes(initrdStart, initrd);
                initrdEnd = initrdStart + initrd.length;
            }
            byte[] dtb = dtbPath != null ? Files.readAllBytes(new File(dtbPath).toPath())
                    : generateDtb(ramBase, memSize, append, initrdStart, initrdEnd);
            memory.writeBytes(dtbAddr, dtb);

            // The emulator is the SBI firmware, so -bios is ignored and the kernel starts in S mode.
            RiscvSystemCpu cpu = new RiscvSystemCpu(memory, out);
            cpu.startInSupervisorMode(entry, dtbAddr, ramBase + memSize - 0x100000);

            // Run
            long steps = 0;
            while (!cpu.halted()) {
                if (maxSteps > 0 && steps >= maxSteps) {
                    err.println("instruction limit reached");
                    return 124;
                }
                cpu.step();
                steps++;
            }
            return cpu.exitCode();
        } finally {
            memory.close();
        }
    }

    /** Describes the machine that {@link RiscvSystemCpu} emulates. */
    private static byte[] generateDtb(long ramBase, long memSize, String bootargs, long initrdStart, long initrdEnd) {
        int cpuInterruptController = 1; // phandle
        FdtBuilder b = new FdtBuilder();
        b.beginNode("");
        b.propU32("#address-cells", 2);
        b.propU32("#size-cells", 2);
        b.propString("compatible", "riscv-virtio");
        b.propString("model", "cpucompat,riscv-system");

        b.beginNode("chosen");
        b.propString("bootargs", bootargs);
        b.propString("stdout-path", "/soc/uart@10010000");
        if (initrdStart != 0) {
            b.propU64("linux,initrd-start", initrdStart);
            b.propU64("linux,initrd-end", initrdEnd);
        }
        b.endNode();

        b.beginNode("cpus");
        b.propU32("#address-cells", 1);
        b.propU32("#size-cells", 0);
        b.propU32("timebase-frequency", 10000000);
        b.beginNode("cpu@0");
        b.propString("device_type", "cpu");
        b.propU32("reg", 0);
        b.propString("status", "okay");
        b.propString("compatible", "riscv");
        b.propString("riscv,isa", "rv64imac_zicsr_zifencei");
        b.propString("riscv,isa-base", "rv64i");
        b.propStringList("riscv,isa-extensions", "i", "m", "a", "c", "zicntr", "zicsr", "zifencei");
        b.propString("mmu-type", "riscv,sv39");
        b.beginNode("interrupt-controller");
        b.propU32("#interrupt-cells", 1);
        b.propEmpty("interrupt-controller");
        b.propString("compatible", "riscv,cpu-intc");
        b.propU32("phandle", cpuInterruptController);
        b.endNode();
        b.endNode();
        b.endNode();

        b.beginNode("memory@80000000");
        b.propString("device_type", "memory");
        b.propU32Array("reg", region(ramBase, memSize));
        b.endNode();

        b.beginNode("soc");
        b.propU32("#address-cells", 2);
        b.propU32("#size-cells", 2);
        b.propString("compatible", "simple-bus");
        b.propEmpty("ranges");
        b.beginNode("clint@2000000");
        b.propString("compatible", "riscv,clint0");
        b.propU32Array("reg", region(0x02000000L, 0x10000));
        b.propU32Array("interrupts-extended",
                new int[]{cpuInterruptController, 3, cpuInterruptController, 7});
        b.endNode();
        b.beginNode("uart@10010000");
        b.propString("compatible", "ns16550a");
        b.propU32Array("reg", region(0x10010000L, 0x100));
        b.propU32("clock-frequency", 1843200);
        b.propU32("reg-shift", 0);
        b.endNode();
        b.endNode();
        b.endNode();
        return b.finish();
    }

    /** A "reg" entry with two address cells and two size cells. */
    private static int[] region(long address, long size) {
        return new int[]{(int) (address >>> 32), (int) address, (int) (size >>> 32), (int) size};
    }
}
