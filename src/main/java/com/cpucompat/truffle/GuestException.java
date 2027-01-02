/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.nodes.Node;

/**
 * Reports a guest failure (bad image, unsupported instruction, memory fault) to
 * Polyglot embedders as a guest error instead of an internal interpreter error.
 */
@SuppressWarnings("serial")
final class GuestException extends AbstractTruffleException {
    GuestException(RuntimeException cause, Node location) {
        super(cause.getMessage(), cause, UNLIMITED_STACK_TRACE, location);
    }
}
