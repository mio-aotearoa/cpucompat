/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.Arch;
import com.cpucompat.memory.Memory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Loads thin, little-endian 64-bit Mach-O executables for x86-64 and arm64. */
public final class MachOLoader {
    private static final int MAGIC_64 = 0xFEEDFACF;
    private static final int CPU_TYPE_X86_64 = 0x01000007;
    private static final int CPU_TYPE_ARM64 = 0x0100000C;
    private static final int MH_EXECUTE = 2;
    private static final int LC_SEGMENT_64 = 0x19;
    private static final int LC_UNIXTHREAD = 0x5;
    private static final int LC_MAIN = 0x80000028;
    private static final int LC_LOAD_DYLIB = 0xC;
    private static final int LC_LOAD_WEAK_DYLIB = 0x80000018;
    private static final int LC_REEXPORT_DYLIB = 0x8000001F;
    private static final int LC_LOAD_DYLINKER = 0xE;

    private MachOLoader() {
    }

    public static boolean isMachO(byte[] image) {
        return image.length >= 4 && (image[0] & 0xFF) == 0xCF
                && (image[1] & 0xFF) == 0xFA && (image[2] & 0xFF) == 0xED
                && (image[3] & 0xFF) == 0xFE;
    }

    public static LoadedElf load(byte[] image, Memory memory) {
        if (!isMachO(image)) {
            throw new ElfException("not a supported Mach-O file");
        }
        if (image.length < 32) {
            throw new ElfException("truncated Mach-O header");
        }
        ByteBuffer buf = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        int cpuType = buf.getInt(4);
        Arch arch = switch (cpuType) {
            case CPU_TYPE_X86_64 -> Arch.X86_64;
            case CPU_TYPE_ARM64 -> Arch.AARCH64;
            default -> throw new ElfException("unsupported Mach-O CPU type " + Integer.toUnsignedString(cpuType));
        };
        if (buf.getInt(12) != MH_EXECUTE) {
            throw new ElfException("only Mach-O executable files are supported");
        }
        int commandCount = buf.getInt(16);
        int commandsSize = buf.getInt(20);
        if (commandCount < 0 || commandsSize < 0 || 32L + commandsSize > image.length) {
            throw new ElfException("Mach-O load commands are outside the file");
        }
        List<Segment> segments = new ArrayList<>();
        long entryOffset = -1;
        long threadEntry = -1;
        int cursor = 32;
        for (int i = 0; i < commandCount; i++) {
            if (cursor > image.length - 8) {
                throw new ElfException("truncated Mach-O load command");
            }
            int command = buf.getInt(cursor);
            int size = buf.getInt(cursor + 4);
            if (size < 8 || size > image.length - cursor) {
                throw new ElfException("invalid Mach-O load command size");
            }
            if (command == LC_SEGMENT_64) {
                if (size < 72) {
                    throw new ElfException("truncated Mach-O segment command");
                }
                long fileOffset = buf.getLong(cursor + 40);
                long vmAddress = buf.getLong(cursor + 24);
                long fileSize = buf.getLong(cursor + 48);
                long vmSize = buf.getLong(cursor + 32);
                if (fileOffset < 0 || fileSize < 0 || vmSize < 0 || fileSize > vmSize
                        || fileOffset > image.length || fileSize > image.length - fileOffset
                        || vmAddress < 0 || vmAddress + vmSize < vmAddress) {
                    throw new ElfException("invalid Mach-O segment");
                }
                if (vmSize > 0) {
                    segments.add(new Segment(vmAddress, vmSize, fileOffset, fileSize,
                            buf.getInt(cursor + 60)));
                }
            } else if (command == LC_MAIN) {
                if (size < 24) {
                    throw new ElfException("truncated Mach-O entry command");
                }
                entryOffset = buf.getLong(cursor + 8);
            } else if (command == LC_UNIXTHREAD) {
                if (size >= 152 && arch == Arch.X86_64) {
                    threadEntry = buf.getLong(cursor + 144);
                } else if (size >= 280 && arch == Arch.AARCH64) {
                    threadEntry = buf.getLong(cursor + 272); // after x0-x28, fp, lr and sp
                }
            } else if (command == LC_LOAD_DYLIB || command == LC_LOAD_WEAK_DYLIB
                    || command == LC_REEXPORT_DYLIB || command == LC_LOAD_DYLINKER) {
                throw new ElfException("dynamic Mach-O executables are not supported");
            }
            cursor += size;
        }
        if (segments.isEmpty() || (entryOffset < 0 && threadEntry < 0)) {
            throw new ElfException("Mach-O has no loadable segments or entry point");
        }
        long entry = -1;
        long imageStart = Long.MAX_VALUE;
        long imageEnd = 0;
        List<LoadedElf.Segment> loaded = new ArrayList<>();
        for (Segment segment : segments) {
            if (segment.vmAddress == 0 && segment.fileSize == 0) {
                continue;
            }
            memory.mapRegion(segment.vmAddress, segment.vmSize);
            if (segment.fileSize > 0) {
                memory.writeBytes(segment.vmAddress, image, (int) segment.fileOffset, (int) segment.fileSize);
            }
            if (entryOffset >= segment.fileOffset && entryOffset < segment.fileOffset + segment.fileSize) {
                entry = segment.vmAddress + entryOffset - segment.fileOffset;
            }
            loaded.add(new LoadedElf.Segment(segment.vmAddress, segment.vmSize, segment.fileSize,
                    elfFlags(segment.protections), true));
            imageStart = Math.min(imageStart, segment.vmAddress);
            imageEnd = Math.max(imageEnd, segment.vmAddress + segment.vmSize);
        }
        if (entry < 0) {
            entry = threadEntry;
        }
        if (entry < 0) {
            throw new ElfException("Mach-O entry point is not in a loadable segment");
        }
        return new LoadedElf(arch, entry, 0, imageStart, Memory.alignUp(imageEnd), List.copyOf(loaded), true);
    }

    /** Converts VM_PROT_READ/WRITE/EXECUTE (1/2/4) to PF_R/PF_W/PF_X (4/2/1). */
    private static int elfFlags(int protections) {
        return ((protections & 1) << 2) | (protections & 2) | ((protections >>> 2) & 1);
    }

    private record Segment(long vmAddress, long vmSize, long fileOffset, long fileSize, int protections) {
    }
}
