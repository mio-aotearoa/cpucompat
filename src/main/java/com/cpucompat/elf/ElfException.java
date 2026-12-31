/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.elf;

/** The input is not an ELF64 little-endian executable we can load. */
public final class ElfException extends RuntimeException {
    public ElfException(String message) {
        super(message);
    }
}
