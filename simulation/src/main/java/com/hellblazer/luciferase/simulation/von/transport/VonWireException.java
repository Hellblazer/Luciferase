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
 * length, a truncated body, bytes that do not parse as a protobuf {@code VonEnvelope}, an unset message
 * kind, a list over its limit, a frame that is too slow, or a field that fails validation. The receiver
 * closes that connection and nothing from the frame reaches the message handler. On the send side it means
 * the message cannot be encoded within the wire limits.
 * <p>
 * {@link #kind()} says which rule fired, so callers and tests do not have to match message text. Neither the
 * message nor the cause contains a string taken from the frame: the message names fields, limits and the
 * declared length (a number), and a runtime exception raised while converting a peer's frame is not kept as
 * the cause, because its message can quote the frame. The messages of protobuf's own parse exceptions, which
 * are kept, are fixed texts.
 *
 * @author hal.hildebrand
 */
public class VonWireException extends IOException {

    private static final long serialVersionUID = 2L;

    /** Which rule rejected the frame. */
    public enum Kind {
        /** The declared or encoded length is outside {@code 1..MAX_FRAME_BYTES}. */
        BAD_LENGTH,
        /** The stream ended inside a frame. */
        TRUNCATED,
        /** The body does not parse, or nests deeper than the schema allows. */
        MALFORMED,
        /** The envelope holds no known message kind. */
        UNKNOWN_KIND,
        /** A repeated field has more entries than its limit. */
        LIST_LIMIT,
        /** A required field is missing, or a field value is invalid. */
        INVALID_FIELD,
        /** The frame was not completed within the per-frame deadline. */
        TOO_SLOW
    }

    private final Kind kind;

    public VonWireException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public VonWireException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
