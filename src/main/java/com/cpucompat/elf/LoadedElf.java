/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

import com.cpucompat.Arch;
import java.util.List;

/** Result of loading a static ELF64 executable into guest memory. */
public record LoadedElf(Arch arch, long entry, long loadBias, long imageStart, long imageEnd,
                        List<Segment> segments) {

    public record Segment(long address, long memorySize, long fileSize, int flags, boolean load) {
    }
}
