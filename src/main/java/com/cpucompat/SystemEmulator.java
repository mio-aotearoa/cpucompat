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
import java.util.ArrayList;
import java.util.List;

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
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("-kernel")) { kernel = args[++i]; }
            else if (a.equals("-bios")) { bios = args[++i]; }
            else if (a.equals("-dtb")) { dtbPath = args[++i]; }
            else if (a.equals("-initrd")) { initrdPath = args[++i]; }
            else if (a.equals("-append")) { append = args[++i]; }
            else if (a.equals("-m")) { memMB = Long.parseLong(args[++i]); }
            else if (a.equals("--max-steps")) { maxSteps = Long.parseLong(args[++i]); }
            else if (a.equals("-nographic")) { /* default */ }
            else if (a.startsWith("-")) { /* ignore */ if (i+1 < args.length && !args[i+1].startsWith("-")) i++; }
            else { if (kernel == null) kernel = a; }
        }
        if (kernel == null) {
            err.println("cpucompat: -kernel required for system mode");
            return 2;
        }
        try {
            return runSystem(kernel, bios, dtbPath, initrdPath, append, memMB, maxSteps, out, err);
        } catch (Exception e) {
            err.println("cpucompat: " + e);
            return 1;
        }
    }

    private static int runSystem(String kernelPath, String biosPath, String dtbPath, String initrdPath,
                                String append, long memMB, long maxSteps, PrintStream out, PrintStream err) throws IOException {
        long memSize = memMB * 1024 * 1024;
        Memory memory = new Memory();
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

        // initrd
        long initrdStart = 0, initrdEnd = 0;
        if (initrdPath != null) {
            byte[] initrd = Files.readAllBytes(new File(initrdPath).toPath());
            initrdStart = ramBase + memSize - initrd.length - 0x100000;
            initrdStart &= ~0xFFF;
            memory.writeBytes(initrdStart, initrd);
            initrdEnd = initrdStart + initrd.length;
        }

        // DTB
        long dtbAddr;
        if (dtbPath != null) {
            byte[] dtb = Files.readAllBytes(new File(dtbPath).toPath());
            dtbAddr = ramBase + memSize - 0x200000;
            memory.writeBytes(dtbAddr, dtb);
        } else {
            dtbAddr = ramBase + memSize - 0x200000;
            byte[] dtb = generateDtb(memSize, append, initrdStart, initrdEnd);
            memory.writeBytes(dtbAddr, dtb);
        }

        // BIOS/firmware: if provided load at 0x80000000? We'll ignore and start in S-mode directly.
        // Set up CPU
        RiscvSystemCpu cpu = new RiscvSystemCpu(memory, out, err, (int)memSize);
        long stackTop = ramBase + memSize - 0x100000;
        cpu.init(entry, stackTop);
        // start in S-mode: set mode via mstatus? CPU init sets M-mode. We need S-mode. 
        // Set pc=entry, mode=S: use reflection? Add a method. We'll call cpu.enterSupervisorMode(entry, dtbAddr, stackTop)
        // Instead, simulate M-mode firmware: set mepc=entry, mstatus.MPP=S, then MRET. We'll just set fields via a helper.
        cpu.startInSupervisorMode(entry, dtbAddr, stackTop);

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
    }

    public static void startInSupervisorModeHelper() {}

    // DTB generation minimal
    private static byte[] generateDtb(long memSize, String bootargs, long initrdStart, long initrdEnd) {
        // Build FDT manually.
        List<Byte> struct = new ArrayList<>();
        List<Byte> strings = new ArrayList<>();
        // We'll use a simple approach: use a byte buffer.
        java.io.ByteArrayOutputStream sb = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream st = new java.io.ByteArrayOutputStream();
        // helper to intern string
        java.util.Map<String,Integer> strOff = new java.util.HashMap<>();
        // We'll just write property names inline and record offsets.
        // This is complex; instead generate a very minimal DTB using a template? 
        // For now, return a minimal valid FDT with root node and memory.
        // Use a small FDT builder.
        FdtBuilder b = new FdtBuilder();
        b.beginNode("");
        b.propString("#address-cells", null); // placeholder
        // We'll implement properties as u32
        b.propU32("#address-cells", 2);
        b.propU32("#size-cells", 2);
        b.propString("compatible", "riscv-virtio");
        b.propString("model", "riscv-virtio,qemu");
        // chosen
        b.beginNode("chosen");
        b.propString("bootargs", bootargs);
        if (initrdStart != 0) {
            b.propU64("linux,initrd-start", initrdStart);
            b.propU64("linux,initrd-end", initrdEnd);
        }
        b.endNode();
        // cpus
        b.beginNode("cpus");
        b.propU32("#address-cells", 1);
        b.propU32("#size-cells", 0);
        b.propU32("timebase-frequency", 10000000);
        b.beginNode("cpu@0");
        b.propString("device_type", "cpu");
        b.propU32("reg", 0);
        b.propString("status", "okay");
        b.propString("compatible", "riscv");
        b.propString("riscv,isa", "rv64imac");
        b.propU32("phandle", 1);
        b.endNode();
        b.endNode();
        // memory
        b.beginNode("memory@80000000");
        b.propString("device_type", "memory");
        // reg = <0x0 0x80000000 0x0 memSize>
        b.propU32Array("reg", new int[]{0, (int)(0x80000000L>>>32), (int)0x80000000L, (int)(memSize>>>32), (int)(memSize & 0xFFFFFFFFL)});
        b.endNode();
        // soc
        b.beginNode("soc");
        b.propU32("#address-cells", 2);
        b.propU32("#size-cells", 2);
        b.propString("compatible", "simple-bus");
        b.propEmpty("ranges");
        b.beginNode("clint@2000000");
        b.propString("compatible", "riscv,clint0");
        b.propU32Array("reg", new int[]{0, 0x02000000, 0, 0x10000});
        b.propU32Array("interrupts-extended", new int[]{1, 3, 1, 7});
        b.endNode();
        b.beginNode("uart@10010000");
        b.propString("compatible", "ns16550a");
        b.propU32Array("reg", new int[]{0, 0x10010000, 0, 0x100});
        b.propU32("clock-frequency", 1843200);
        b.propU32("reg-shift", 0);
        b.endNode();
        b.endNode();
        b.endNode();
        return b.finish();
    }
}
