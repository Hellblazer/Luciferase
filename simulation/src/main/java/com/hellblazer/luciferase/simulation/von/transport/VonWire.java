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

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Framing of the VoN socket transport (RDR-004 Direction B, Luciferase-irh).
 * <p>
 * A frame is a 4-byte big-endian length {@code N} followed by {@code N} bytes holding one serialized
 * {@code VonEnvelope} (see {@code grpc/src/main/proto/lucien/von.proto}). {@code N} must be in
 * {@code 1..MAX_FRAME_BYTES}. The reader checks the declared length before it allocates the body, so a
 * peer cannot make the receiver allocate more than {@link #MAX_FRAME_BYTES} per connection. The bound is
 * the 512 KiB the old {@code ObjectInputFilter} applied ({@code maxbytes}), which holds a GhostSync of
 * {@link VonWireConverter#MAX_GHOSTS} ghosts with room to spare.
 * <p>
 * A Java serialization stream starts with {@code 0xACED0005}; read as a length that is negative, so a peer
 * that still speaks the old wire is rejected at the first four bytes and nothing is deserialized.
 * <p>
 * This class never deserializes a Java object: the only decoder is the generated protobuf parser, which
 * builds closed message types.
 *
 * @author hal.hildebrand
 */
public final class VonWire {

    /** Largest accepted frame body, in bytes (512 KiB). */
    public static final int MAX_FRAME_BYTES = 524_288;

    private VonWire() {
    }

    /**
     * Encode, frame and write one message, then flush.
     *
     * @throws VonWireException if the message fails validation or encodes to more than {@link #MAX_FRAME_BYTES}
     * @throws IOException      if the write fails
     */
    public static void writeFrame(OutputStream out, TransportVonMessage message) throws IOException {
        var body = VonWireConverter.toProto(message).toByteArray();
        if (body.length == 0 || body.length > MAX_FRAME_BYTES) {
            throw new VonWireException("encoded message is " + body.length + " bytes; limit is " + MAX_FRAME_BYTES);
        }
        var frame = new byte[4 + body.length];
        frame[0] = (byte) (body.length >>> 24);
        frame[1] = (byte) (body.length >>> 16);
        frame[2] = (byte) (body.length >>> 8);
        frame[3] = (byte) body.length;
        System.arraycopy(body, 0, frame, 4, body.length);
        out.write(frame);
        out.flush();
    }

    /**
     * Read and decode one frame.
     *
     * @return the message, or {@code null} if the stream ended cleanly before the first byte of a frame
     * @throws VonWireException if the length is not in {@code 1..MAX_FRAME_BYTES}, the stream ends inside
     *                          a frame, the body does not parse, or the message fails validation
     * @throws IOException      if the read fails (including a read timeout)
     */
    public static TransportVonMessage readFrame(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        var header = new byte[4];
        header[0] = (byte) first;
        readFully(in, header, 1, 3, "length prefix");
        int length = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16)
                     | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (length <= 0 || length > MAX_FRAME_BYTES) {
            throw new VonWireException("declared frame length " + length + " (0x" + Integer.toHexString(length)
                                       + ") outside 1.." + MAX_FRAME_BYTES);
        }
        var body = new byte[length];
        readFully(in, body, 0, length, "frame body of " + length + " bytes");
        VonEnvelope envelope;
        try {
            envelope = VonEnvelope.parseFrom(body);
        } catch (InvalidProtocolBufferException e) {
            throw new VonWireException("frame does not parse as a VonEnvelope: " + e.getMessage(), e);
        }
        return VonWireConverter.fromProto(envelope);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len, String what) throws IOException {
        int done = 0;
        while (done < len) {
            int n;
            try {
                n = in.read(buf, off + done, len - done);
            } catch (EOFException e) {
                n = -1;
            }
            if (n < 0) {
                throw new VonWireException("stream ended after " + done + " of " + len + " bytes of " + what);
            }
            done += n;
        }
    }
}
