/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.Arch;
import java.util.List;

/** Result of loading an ELF executable or shared object into guest memory. */
public record LoadedElf(Arch arch, long entry, long loadBias, long imageStart, long imageEnd,
                        List<Segment> segments, boolean darwin, String interp, long phdr,
                        int phentsize, int phnum) {

    public LoadedElf(Arch arch, long entry, long loadBias, long imageStart, long imageEnd,
                     List<Segment> segments) {
        this(arch, entry, loadBias, imageStart, imageEnd, segments, false, null, 0, 0, 0);
    }

    public LoadedElf(Arch arch, long entry, long loadBias, long imageStart, long imageEnd,
                     List<Segment> segments, boolean darwin) {
        this(arch, entry, loadBias, imageStart, imageEnd, segments, darwin, null, 0, 0, 0);
    }

    public record Segment(long address, long memorySize, long fileSize, int flags, boolean load) {
    }
}
