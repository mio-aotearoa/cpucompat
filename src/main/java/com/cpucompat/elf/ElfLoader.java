/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.Arch;
import com.cpucompat.memory.Memory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Loads little-endian static ELF executables (ELF32 and ELF64, ET_EXEC and
 * ET_DYN). Dynamic executables, which need a run-time linker, are rejected.
 */
public final class ElfLoader {
    private static final int ELFCLASS32 = 1;
    private static final int ELFCLASS64 = 2;
    private static final int ET_EXEC = 2;
    private static final int ET_DYN = 3;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int PT_INTERP = 3;
    private static final long PIE_BASE_64 = 0x40_0000L;
    private static final long PIE_BASE_32 = 0x1000_0000L;

    private ElfLoader() {
    }

    private record Ph(int type, int flags, long offset, long vaddr, long filesz, long memsz) {
    }

    public static LoadedElf load(byte[] image, Memory memory) {
        if (image.length < 52
                || image[0] != 0x7F || image[1] != 'E' || image[2] != 'L' || image[3] != 'F') {
            throw new ElfException("not an ELF file");
        }
        if (image[5] != 1 && image[5] != 2) {
            throw new ElfException("unsupported ELF byte order " + (image[5] & 0xFF));
        }
        boolean littleEndian = image[5] == 1;
        int elfClass = image[4] & 0xFF;
        return switch (elfClass) {
            case ELFCLASS32 -> load32(image, memory, littleEndian);
            case ELFCLASS64 -> load64(image, memory, littleEndian);
            default -> throw new ElfException("unsupported ELF class " + elfClass);
        };
    }

    private static LoadedElf load64(byte[] image, Memory memory, boolean littleEndian) {
        if (image.length < 64) {
            throw new ElfException("truncated ELF64 header");
        }
        ByteBuffer buf = ByteBuffer.wrap(image)
                .order(littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int type = Short.toUnsignedInt(buf.getShort(16));
        int machine = Short.toUnsignedInt(buf.getShort(18));
        int elfFlags = buf.getInt(48);
        Arch arch = Arch.fromElf(machine, 64);
        // RISC-V 128 has no official ELF class. Use ELF64 with a marker flag.
        if (arch == Arch.RISCV64 && (elfFlags & Arch.RISCV128_ELF_FLAG) != 0) {
            arch = Arch.RISCV128;
        }
        if (arch == Arch.PPC64_BE && littleEndian) {
            arch = Arch.PPC64_LE;
        }
        if (arch == null) {
            throw new ElfException("unsupported ELF64 machine " + machine);
        }
        if (arch.littleEndian() != littleEndian) {
            throw new ElfException("ELF byte order does not match " + arch.displayName());
        }
        if (type != ET_EXEC && type != ET_DYN) {
            throw new ElfException("only executable ELF files are supported (e_type=" + type + ")");
        }
        long entry = buf.getLong(24);
        long phoff = buf.getLong(32);
        int phentsize = Short.toUnsignedInt(buf.getShort(54));
        int phnum = Short.toUnsignedInt(buf.getShort(56));
        if (phnum == 0) {
            throw new ElfException("ELF has no program headers");
        }
        if (phentsize < 56) {
            throw new ElfException("bad program header size " + phentsize);
        }
        if (phoff < 0 || phoff > image.length || (long) phnum * phentsize > image.length - phoff) {
            throw new ElfException("program header table is outside the file");
        }

        List<Ph> loads = new ArrayList<>();
        long minVaddr = Long.MAX_VALUE;
        for (int i = 0; i < phnum; i++) {
            int base = (int) (phoff + (long) i * phentsize);
            int pType = buf.getInt(base);
            int flags = buf.getInt(base + 4);
            long offset = buf.getLong(base + 8);
            long vaddr = buf.getLong(base + 16);
            long filesz = buf.getLong(base + 32);
            long memsz = buf.getLong(base + 40);
            rejectDynamic(pType);
            if (pType == PT_LOAD) {
                if (filesz < 0 || memsz < 0 || filesz > memsz) {
                    throw new ElfException("invalid PT_LOAD sizes");
                }
                if (offset < 0 || offset > image.length || filesz > image.length - offset) {
                    throw new ElfException("PT_LOAD segment is outside the file");
                }
                if (vaddr < 0) {
                    throw new ElfException("negative virtual address in PT_LOAD");
                }
                loads.add(new Ph(pType, flags, offset, vaddr, filesz, memsz));
                minVaddr = Math.min(minVaddr, vaddr);
            }
        }
        if (loads.isEmpty()) {
            throw new ElfException("ELF has no loadable segments");
        }

        long bias = 0;
        if (type == ET_DYN) {
            bias = PIE_BASE_64 - Memory.alignDown(minVaddr);
            if (bias < 0) {
                bias = 0;
            }
        }

        List<LoadedElf.Segment> segments = new ArrayList<>();
        long imageStart = Long.MAX_VALUE;
        long imageEnd = 0;
        List<Ph> sorted = new ArrayList<>(loads);
        sorted.sort(Comparator.comparingLong(Ph::vaddr));
        for (Ph ph : sorted) {
            long address = bias + ph.vaddr;
            if (address < 0 || (ph.memsz > 0 && address + ph.memsz < address)) {
                throw new ElfException("PT_LOAD segment address overflow");
            }
            memory.mapRegion(address, ph.memsz);
            if (ph.filesz > 0) {
                memory.writeBytes(address, image, (int) ph.offset, (int) ph.filesz);
            }
            segments.add(new LoadedElf.Segment(address, ph.memsz, ph.filesz, ph.flags, true));
            imageStart = Math.min(imageStart, address);
            imageEnd = Math.max(imageEnd, address + ph.memsz);
        }
        long loadedEntry = bias + entry;
        if (loadedEntry < 0) {
            throw new ElfException("entry point address overflow");
        }
        return new LoadedElf(arch, loadedEntry, bias, imageStart, Memory.alignUp(imageEnd),
                List.copyOf(segments));
    }

    private static LoadedElf load32(byte[] image, Memory memory, boolean littleEndian) {
        if (image.length < 52) {
            throw new ElfException("truncated ELF32 header");
        }
        ByteBuffer buf = ByteBuffer.wrap(image)
                .order(littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int type = Short.toUnsignedInt(buf.getShort(16));
        int machine = Short.toUnsignedInt(buf.getShort(18));
        Arch arch = Arch.fromElf(machine, 32);
        if (arch == null) {
            throw new ElfException("unsupported ELF32 machine " + machine);
        }
        if (arch.littleEndian() != littleEndian) {
            throw new ElfException("ELF byte order does not match " + arch.displayName());
        }
        if (type != ET_EXEC && type != ET_DYN) {
            throw new ElfException("only executable ELF files are supported (e_type=" + type + ")");
        }
        long entry = Integer.toUnsignedLong(buf.getInt(24));
        long phoff = Integer.toUnsignedLong(buf.getInt(28));
        int phentsize = Short.toUnsignedInt(buf.getShort(42));
        int phnum = Short.toUnsignedInt(buf.getShort(44));
        if (phnum == 0) {
            throw new ElfException("ELF has no program headers");
        }
        if (phentsize < 32) {
            throw new ElfException("bad program header size " + phentsize);
        }
        if (phoff > image.length || (long) phnum * phentsize > image.length - phoff) {
            throw new ElfException("program header table is outside the file");
        }

        List<Ph> loads = new ArrayList<>();
        long minVaddr = Long.MAX_VALUE;
        for (int i = 0; i < phnum; i++) {
            int base = (int) (phoff + (long) i * phentsize);
            int pType = buf.getInt(base);
            long offset = Integer.toUnsignedLong(buf.getInt(base + 4));
            long vaddr = Integer.toUnsignedLong(buf.getInt(base + 8));
            long filesz = Integer.toUnsignedLong(buf.getInt(base + 16));
            long memsz = Integer.toUnsignedLong(buf.getInt(base + 20));
            int flags = buf.getInt(base + 24);
            rejectDynamic(pType);
            if (pType == PT_LOAD) {
                if (filesz > memsz) {
                    throw new ElfException("invalid PT_LOAD sizes");
                }
                if (offset > image.length || filesz > image.length - offset) {
                    throw new ElfException("PT_LOAD segment is outside the file");
                }
                loads.add(new Ph(pType, flags, offset, vaddr, filesz, memsz));
                minVaddr = Math.min(minVaddr, vaddr);
            }
        }
        if (loads.isEmpty()) {
            throw new ElfException("ELF has no loadable segments");
        }

        long bias = 0;
        if (type == ET_DYN) {
            bias = PIE_BASE_32 - Memory.alignDown(minVaddr);
            if (bias < 0) {
                bias = 0;
            }
        }
        List<LoadedElf.Segment> segments = new ArrayList<>();
        long imageStart = Long.MAX_VALUE;
        long imageEnd = 0;
        List<Ph> sorted = new ArrayList<>(loads);
        sorted.sort(Comparator.comparingLong(Ph::vaddr));
        for (Ph ph : sorted) {
            long address = bias + ph.vaddr;
            long end = address + ph.memsz;
            if (address > 0xFFFF_FFFFL || end > 0x1_0000_0000L) {
                throw new ElfException("PT_LOAD segment does not fit a 32-bit address space");
            }
            memory.mapRegion(address, ph.memsz);
            if (ph.filesz > 0) {
                memory.writeBytes(address, image, (int) ph.offset, (int) ph.filesz);
            }
            segments.add(new LoadedElf.Segment(address, ph.memsz, ph.filesz, ph.flags, true));
            imageStart = Math.min(imageStart, address);
            imageEnd = Math.max(imageEnd, end);
        }
        long loadedEntry = bias + entry;
        if (loadedEntry > 0xFFFF_FFFFL) {
            throw new ElfException("entry point does not fit a 32-bit address space");
        }
        return new LoadedElf(arch, loadedEntry, bias, imageStart, Memory.alignUp(imageEnd),
                List.copyOf(segments));
    }

    private static void rejectDynamic(int pType) {
        if (pType == PT_INTERP) {
            throw new ElfException("dynamic executable: PT_INTERP is not supported; use a static executable");
        }
        if (pType == PT_DYNAMIC) {
            throw new ElfException("dynamic executable: PT_DYNAMIC is not supported; use a static executable");
        }
    }
}
