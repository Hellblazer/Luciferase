/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.von.transport;

import java.io.IOException;

/**
 * A frame on the VoN socket violated the wire format (RDR-004 Direction B): an impossible or oversize
 * length, a truncated body, bytes that do not parse as a protobuf {@code VonEnvelope}, an unset or unknown
 * message kind, or a field that fails validation. The receiver closes that connection and nothing from the
 * frame reaches the message handler. On the send side it means the message cannot be encoded within the
 * wire limits.
 *
 * @author hal.hildebrand
 */
public class VonWireException extends IOException {

    private static final long serialVersionUID = 1L;

    public VonWireException(String message) {
        super(message);
    }

    public VonWireException(String message, Throwable cause) {
        super(message, cause);
    }
}
