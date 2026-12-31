/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

/** Raised when the guest touches a page that is not mapped. */
public final class MemoryFault extends RuntimeException {
    private final long address;
    private final boolean write;
    private final int size;

    public MemoryFault(long address, boolean write, int size) {
        super("unmapped memory " + (write ? "write" : "read") + " of " + size
                + " byte(s) at 0x" + Long.toHexString(address), null, false, false);
        this.address = address;
        this.write = write;
        this.size = size;
    }

    public long address() {
        return address;
    }

    public boolean isWrite() {
        return write;
    }

    public int size() {
        return size;
    }
}
