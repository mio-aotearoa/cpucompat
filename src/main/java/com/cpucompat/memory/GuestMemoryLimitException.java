/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.memory;

/** Raised when a mapping would exceed the guest memory limit. */
public final class GuestMemoryLimitException extends RuntimeException {
    public GuestMemoryLimitException(long size) {
        super("guest memory limit exceeded while mapping " + Long.toUnsignedString(size) + " byte(s)");
    }
}
