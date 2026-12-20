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

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DiscardUnknownFieldsParser;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Parser;
import com.google.protobuf.WireFormat;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;

/**
 * Framing of the VoN socket transport (RDR-004 Direction B, Luciferase-irh).
 * <p>
 * A frame is a 4-byte big-endian length {@code N} followed by {@code N} bytes holding one serialized
 * {@code VonEnvelope} (see {@code grpc/src/main/proto/lucien/von.proto}). {@code N} must be in
 * {@code 1..MAX_FRAME_BYTES}.
 * <p>
 * <b>What a hostile peer can make the receiver hold.</b> Per connection, one buffer of at most
 * {@link #MAX_FRAME_BYTES} (256 KiB), allocated only after the declared length passed the check. The body
 * is then decoded in three steps, so that the work is bounded by the frame and not by what its bytes expand to
 * (a protobuf message object costs far more than the 2 bytes of an empty entry):
 * <ol>
 *   <li>{@link #scan(byte[])} walks the frame against the schema without building objects. It rejects more
 *       than {@link VonWireConverter#MAX_GHOSTS} ghost or {@link VonWireConverter#MAX_NEIGHBORS} neighbor entries
 *       (counted over the whole frame), a second occurrence of any singular field within one message, and
 *       nesting past {@link #MAX_NESTING}. A frame that would make the parser build 100,000 objects, or decode
 *       100,000 strings, never reaches it. Measured on a 512 KiB frame before this step existed: empty ghost
 *       entries allocated 25 MB and retained 22 MB, empty neighbor entries 40 MB and 18 MB, and unknown fields
 *       44 MB and 21 MB (the last through a plain parser). A 256 KiB frame of repeated one-character {@code type}
 *       strings, which only the singular-field rule stops, allocates 4.2 MB in a plain parse.</li>
 *   <li>The parse stops at a nesting depth of {@link #MAX_NESTING}, which is more than the schema's longest
 *       legitimate path (5 messages). {@link DiscardUnknownFieldsParser} skips fields the schema does not know
 *       without building them: on protobuf 4.28.3, a 256 KiB frame of 65,000 unknown fields allocates about
 *       1 KB, against 23 MB for a plain parse. So unknown fields are not counted, and a newer peer may add fields.</li>
 *   <li>{@link VonWireConverter} validates the result.</li>
 * </ol>
 * What survives step 1 is a frame of at most 256 KiB with at most 1024 ghosts and 1024 neighbors and no
 * repeated singular field, so the parse allocates a small multiple of the frame size. The figures in this
 * comment were taken with {@code ThreadMXBean.getThreadAllocatedBytes} on the decoding thread, warm, on protobuf
 * 4.28.3, by a scratch harness that is not in the tree; the time figures come from the same harness. What the
 * tests pin is stated where it applies. Largest measured legitimate frames, each with one list:
 * <ul>
 *   <li>1000 typical ghosts (133 KB) decode in 0.92 MB, 6.9 times the frame;</li>
 *   <li>1024 ghosts of a fatter shape (302 KB, over the bound) decode in 1.1 MB, 3.6 times the frame;</li>
 *   <li>1024 neighbors with valid bounds (108 KB) decode in 1.3 to 1.4 MB, about 13 times the frame, with the
 *       canonical-key check and the {@code fromTransport} dry run included. It takes 0.8 ms (median of 30,
 *       maximum 5 ms) once the JIT has warmed up, and 29 ms with the JIT off. A test pins a ceiling of 32 MiB
 *       on the allocation and asserts nothing on time.</li>
 * </ul>
 * A frame that carries both a ghost list and a neighbor list is not forbidden by the converter, and no
 * sender produces one. A test builds a frame of 1024 typical ghosts and 1024 neighbors with valid bounds,
 * asserts that it is under the frame bound, and pins the same 32 MiB ceiling on its decode. Frames with fatter
 * ghosts are possible and were not measured.
 * <p>
 * The hostile frames described above, built at the 256 KiB bound, take 0.9 to 1.8 KB each before they are
 * rejected (the repeated-string, empty-ghost and empty-neighbor frames) or decoded (the unknown-field frame,
 * which is a valid message); tests pin each under 1 MiB. For the largest measured single-list frame, one
 * connection holds the 256 KiB buffer plus 1.4 MB of transient parse garbage. With the server's default of
 * 64 connections ({@code SocketServer.DEFAULT_MAX_CONNECTIONS}, the only bound on concurrent parses) that is
 * about 105 MB if every connection decodes such a frame at once. That is a measurement, not a bound: no
 * process-wide cap on concurrent parses exists.
 * <p>
 * <b>Time.</b> The socket's read timeout bounds the idle time between frames. Once the first byte of a
 * frame has arrived, {@link #readFrame(InputStream, Clock, long, ReadTimeout)} also bounds the whole frame:
 * a peer that trickles bytes slowly enough to defeat the per-read timeout is cut off at the deadline. The
 * deadline is measured on {@code Clock.nanoTime()}, so a wall clock stepped backwards does not extend it.
 * <p>
 * A Java serialization stream starts with {@code 0xACED0005}; read as a length that is negative, so a peer
 * that still speaks the old wire is rejected at the first four bytes. This class never deserializes a Java
 * object: the only decoder is the generated protobuf parser, which builds closed message types.
 *
 * @author hal.hildebrand
 */
public final class VonWire {

    /**
     * Largest accepted frame body, in bytes (256 KiB). Measured: a ghost with UUID entity and tree ids,
     * {@code java.lang.String} content and a short value encodes to about 133 bytes, so 1000 ghosts need about
     * 130 KB. The bound leaves about 260 bytes per ghost at 1000 ghosts, which is about 125 characters of
     * content value on top of that shape. Content is a free String chosen by a pluggable codec, so this is a
     * ceiling. {@code P2PGhostChannel.sendBatch} sends at most 1000 ghosts per frame, so a large flush is
     * several frames; when a frame would exceed this bound the channel halves it and retries, and a single
     * ghost that cannot fit is dropped ({@link #writeFrame} refuses the frame before any byte is written); a
     * WARN naming it (bounded) and the cause is logged for the first such ghost and every 100th. The free
     * strings are capped in {@link VonWireConverter}; a message whose capped strings together exceed this bound
     * (for example a message-level entityId of 65,536 characters, up to 192 KB as UTF-8, beside a full
     * neighbor list) is refused the same way.
     */
    public static final int MAX_FRAME_BYTES = 262_144;

    /** Deepest message nesting the decoder accepts. The schema's longest path is 5 messages. */
    public static final int MAX_NESTING = 8;

    /** Default time allowed to read one frame once its first byte has arrived. */
    public static final long DEFAULT_FRAME_DEADLINE_MS = 10_000L;

    /**
     * Entry limits of the repeated fields, by field full name. {@link #scan} fails loudly on a repeated field
     * that is not listed here, and a test pins that the set of repeated fields in {@code von.proto} equals
     * this set.
     */
    static final java.util.Map<String, Integer> LIST_LIMITS = java.util.Map.of(
        "lucien.von.VonGhostList.items", VonWireConverter.MAX_GHOSTS,
        "lucien.von.VonNeighborList.items", VonWireConverter.MAX_NEIGHBORS);

    private static final Parser<VonEnvelope> PARSER = DiscardUnknownFieldsParser.wrap(VonEnvelope.parser());

    /** Sets the socket's read timeout; the deadline logic narrows it while a frame is being read. */
    @FunctionalInterface
    public interface ReadTimeout {
        void set(int millis) throws IOException;
    }

    private VonWire() {
    }

    /**
     * Encode, frame and write one message, then flush. The encoded size is checked before any byte array is
     * built.
     *
     * @throws VonWireException if the message fails validation or encodes to more than {@link #MAX_FRAME_BYTES}
     * @throws IOException      if the write fails
     */
    public static void writeFrame(OutputStream out, TransportVonMessage message) throws IOException {
        var envelope = VonWireConverter.toProto(message);
        int size = envelope.getSerializedSize();
        if (size <= 0 || size > MAX_FRAME_BYTES) {
            throw new VonWireException(VonWireException.Kind.BAD_LENGTH,
                                       "encoded message is " + size + " bytes; limit is " + MAX_FRAME_BYTES);
        }
        var frame = new byte[4 + size];
        frame[0] = (byte) (size >>> 24);
        frame[1] = (byte) (size >>> 16);
        frame[2] = (byte) (size >>> 8);
        frame[3] = (byte) size;
        var body = envelope.toByteArray();
        System.arraycopy(body, 0, frame, 4, size);
        out.write(frame);
        out.flush();
    }

    /**
     * Read and decode one frame with no per-frame deadline (the caller's read timeout still applies per read).
     *
     * @see #readFrame(InputStream, Clock, long, ReadTimeout)
     */
    public static TransportVonMessage readFrame(InputStream in) throws IOException {
        return readFrame(in, null, 0L, null);
    }

    /**
     * Read and decode one frame.
     *
     * @param clock           the clock the per-frame deadline is measured on, or {@code null} for none
     * @param deadlineMillis  time allowed from the first byte of the frame to its last
     * @param readTimeout     called before each read of a frame with the time left, so that a blocked read
     *                        cannot outlast the deadline; may be {@code null}
     * @return the message, or {@code null} if the stream ended cleanly before the first byte of a frame
     * @throws VonWireException if the length is not in {@code 1..MAX_FRAME_BYTES}, the stream ends inside a
     *                          frame, the frame is too slow, the body does not parse, or the message fails
     *                          validation
     * @throws IOException      if the read fails, including the caller's idle timeout before the first byte
     */
    public static TransportVonMessage readFrame(InputStream in, Clock clock, long deadlineMillis,
                                                ReadTimeout readTimeout) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        var frameTime = clock == null ? null : new FrameTime(clock.nanoTime());
        var header = new byte[4];
        header[0] = (byte) first;
        readFully(in, header, 1, 3, "length prefix", clock, frameTime, deadlineMillis, readTimeout);
        int length = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16)
                     | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (length <= 0 || length > MAX_FRAME_BYTES) {
            throw new VonWireException(VonWireException.Kind.BAD_LENGTH,
                                       "declared frame length " + length + " (0x" + Integer.toHexString(length)
                                       + ") outside 1.." + MAX_FRAME_BYTES);
        }
        var body = new byte[length];
        readFully(in, body, 0, length, "frame body of " + length + " bytes", clock, frameTime, deadlineMillis,
                  readTimeout);
        return decode(body);
    }

    /** Scan, parse and convert one frame body. Package-private so tests can drive the decoder directly. */
    static TransportVonMessage decode(byte[] body) throws VonWireException {
        scan(body);
        VonEnvelope envelope;
        try {
            var input = CodedInputStream.newInstance(body);
            input.setRecursionLimit(MAX_NESTING);
            envelope = PARSER.parseFrom(input);
        } catch (InvalidProtocolBufferException e) {
            throw new VonWireException(VonWireException.Kind.MALFORMED,
                                       "frame does not parse as a VonEnvelope: " + e.getMessage(), e);
        }
        return VonWireConverter.fromProto(envelope);
    }

    /**
     * Walk the frame against the schema without building any object, and reject it when a repeated field has
     * more entries than its limit in {@link #LIST_LIMITS} (summed over the whole frame, because protobuf merges
     * repeated occurrences), when a singular field occurs twice in one message, or when messages nest deeper
     * than {@link #MAX_NESTING}. A repeated field with no entry in {@code LIST_LIMITS} is
     * refused as {@code MALFORMED}: the schema gained a repeated field and this class was not updated
     * (the contract test fails the build first).
     * Fields the schema does not know, and known fields sent with the wrong wire type, are skipped without
     * being stored, as the parser skips them.
     *
     * @throws VonWireException {@code LIST_LIMIT} past a limit, {@code MALFORMED} if the structure is broken,
     *                          repeats a singular field or nests too deep
     */
    static void scan(byte[] body) throws VonWireException {
        scan(body, VonEnvelope.getDescriptor());
    }

    /** {@link #scan(byte[])} against another root message type, so a test can show the unregistered-repeated failure. */
    static void scan(byte[] body, Descriptors.Descriptor root) throws VonWireException {
        try {
            var in = CodedInputStream.newInstance(body);
            in.setRecursionLimit(MAX_NESTING);
            scanMessage(in, root, 1, new java.util.HashMap<>());
        } catch (VonWireException e) {
            throw e;
        } catch (IOException e) {
            throw new VonWireException(VonWireException.Kind.MALFORMED,
                                       "frame structure is broken: " + e.getMessage(), e);
        }
    }

    private static void scanMessage(CodedInputStream in, Descriptors.Descriptor type, int depth,
                                    java.util.Map<Descriptors.FieldDescriptor, int[]> counts) throws IOException {
        long seen = 0;   // singular fields met in this message; every field number in the schema is below 64
        int tag;
        while ((tag = in.readTag()) != 0) {
            var field = type.findFieldByNumber(WireFormat.getTagFieldNumber(tag));
            Integer limit = null;
            if (field != null && field.isRepeated()) {
                limit = LIST_LIMITS.get(field.getFullName());
                if (limit == null) {
                    // A schema change, not a peer's fault, but the peer's frame is what met it: refuse the frame
                    // instead of letting an unchecked exception end the connection thread. The contract test
                    // fails the build when the schema gains a repeated field with no limit.
                    throw new VonWireException(VonWireException.Kind.MALFORMED, "repeated field "
                                                                                 + field.getFullName()
                                                                                 + " has no entry limit in VonWire.LIST_LIMITS");
                }
            }
            if (field == null || WireFormat.getTagWireType(tag) != expectedWireType(field)) {
                if (!in.skipField(tag)) {
                    throw new VonWireException(VonWireException.Kind.MALFORMED, "unbalanced group end");
                }
                continue;
            }
            if (limit == null) {
                long bit = 1L << field.getNumber();
                if ((seen & bit) != 0) {
                    throw new VonWireException(VonWireException.Kind.MALFORMED,
                                               field.getFullName() + " occurs twice in one message");
                }
                seen |= bit;
            } else {
                var count = counts.computeIfAbsent(field, f -> new int[1]);
                if (++count[0] > limit) {
                    throw new VonWireException(VonWireException.Kind.LIST_LIMIT,
                                               field.getFullName() + " has more than " + limit + " entries");
                }
            }
            if (field.getType() != Descriptors.FieldDescriptor.Type.MESSAGE) {
                in.skipField(tag);
                continue;
            }
            if (depth >= MAX_NESTING) {
                throw new VonWireException(VonWireException.Kind.MALFORMED, "messages nest deeper than " + MAX_NESTING);
            }
            int length = in.readRawVarint32();
            int saved = in.pushLimit(length);
            scanMessage(in, field.getMessageType(), depth + 1, counts);
            in.checkLastTagWas(0);
            in.popLimit(saved);
        }
    }

    private static int expectedWireType(Descriptors.FieldDescriptor field) {
        return switch (field.getType()) {
            case DOUBLE, FIXED64, SFIXED64 -> WireFormat.WIRETYPE_FIXED64;
            case FLOAT, FIXED32, SFIXED32 -> WireFormat.WIRETYPE_FIXED32;
            case STRING, BYTES, MESSAGE -> WireFormat.WIRETYPE_LENGTH_DELIMITED;
            case GROUP -> WireFormat.WIRETYPE_START_GROUP;
            default -> WireFormat.WIRETYPE_VARINT;
        };
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len, String what, Clock clock,
                                  FrameTime frameTime, long deadlineMillis, ReadTimeout readTimeout) throws IOException {
        int done = 0;
        while (done < len) {
            if (clock != null) {
                // Elapsed time comes from the monotonic counter, so a wall clock that is stepped backwards
                // cannot give the peer more time. FrameTime adds up only forward movement, so a
                // counter that is not monotonic cannot give it more time either (a step back adds nothing).
                long elapsedMillis = frameTime.elapsedMillis(clock.nanoTime());
                long remaining = deadlineMillis - elapsedMillis;
                if (remaining <= 0) {
                    throw tooSlow(what);
                }
                if (readTimeout != null) {
                    // remaining is at most deadlineMillis, because elapsed time is never negative.
                    readTimeout.set((int) Math.min(remaining, Integer.MAX_VALUE));
                }
            }
            int n;
            try {
                n = in.read(buf, off + done, len - done);
            } catch (SocketTimeoutException e) {
                if (clock != null) {
                    throw tooSlow(what);
                }
                throw e;
            }
            if (n < 0) {
                throw new VonWireException(VonWireException.Kind.TRUNCATED,
                                           "stream ended after " + done + " of " + len + " bytes of " + what);
            }
            done += n;
        }
    }

    /**
     * The time a frame has taken, measured from its first byte on the counter the caller's clock reports. It adds
     * up the forward movement between readings and ignores a backward step, so elapsed time never decreases: a
     * counter that steps back after 9 s of a 10 s deadline leaves 1 s, not a fresh 10 s, and it does not stall
     * the deadline either (a plain running maximum would, until the counter climbed past its old peak). Used by
     * one thread for one frame.
     */
    private static final class FrameTime {
        private long lastNanos;
        private long elapsedNanos;

        FrameTime(long startNanos) {
            this.lastNanos = startNanos;
        }

        long elapsedMillis(long nowNanos) {
            if (nowNanos > lastNanos) {
                elapsedNanos += nowNanos - lastNanos;
            }
            lastNanos = nowNanos;   // after a step back, later forward movement counts again from the new reading
            return elapsedNanos / 1_000_000L;
        }
    }

    private static VonWireException tooSlow(String what) {
        return new VonWireException(VonWireException.Kind.TOO_SLOW, "frame not completed in time while reading " + what);
    }
}
