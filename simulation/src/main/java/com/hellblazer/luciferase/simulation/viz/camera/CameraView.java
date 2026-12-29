/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import javax.vecmath.Point3f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * What one viewer has been sent, and the next message to bring it up to date: every entity within {@link #REACH} of its
 * camera, the nearest {@link #MOST} when there are more, and nothing else.
 * <p>
 * A connection delivers messages in order and without gaps, so a message holds only what the one before it did not say.
 * It must be sent, and before any later one: a viewer that missed one cannot read the next.
 * <p>
 * <b>The message</b>, little-endian. Positions are whole numbers of 1/{@value CameraFrame#STEPS} unit.
 * <table>
 *   <caption>An update</caption>
 *   <tr><th>bytes</th><th>what</th></tr>
 *   <tr><td>0</td><td>kind: {@value #FULL} a full list, before which the viewer forgets what it has, or {@value #CHANGES}</td></tr>
 *   <tr><td>1</td><td>flags: {@value #CROWDED} when there are more in reach than are sent</td></tr>
 *   <tr><td>2 to 3</td><td>K, how many entities the viewer has; 0 in a full list</td></tr>
 *   <tr><td>4 to 5</td><td>N, how many new ones follow</td></tr>
 *   <tr><td>6 to 7</td><td>0</td></tr>
 *   <tr><td>8 to 11</td><td>the connection's number</td></tr>
 *   <tr><td>12 to 15</td><td>the tick</td></tr>
 *   <tr><td>16 to 27</td><td>the corner that full positions count from: three signed numbers</td></tr>
 *   <tr><td>K bits</td><td>for each entity the viewer has, in the order it has them: 1 when it stays. The lowest bit first,
 *       the last byte filled up with 0</td></tr>
 *   <tr><td>3 or 7 each</td><td>for each that stays: how far it is, in three signed bytes, from where its last movement
 *       would have put it; or, when that does not fit, {@value #ESCAPE} and its full position</td></tr>
 *   <tr><td>11 each</td><td>for each new one: its number (4), its full position (6) and its species, the ordinal of its
 *       {@link com.hellblazer.luciferase.simulation.entity.EntityType} or 255 (1)</td></tr>
 * </table>
 * A full position is three unsigned numbers of two bytes, from the corner. The new ones go to the end of the viewer's
 * list. Where its last movement would have put an entity: at {@code p + round(m * t / u)}, where {@code p} is its position
 * in the message before, {@code m} what it moved by then in {@code u} ticks, and {@code t} the ticks since; {@code round}
 * goes to the nearest whole number, up from a half. An entity that was new then has not moved.
 * <p>
 * Not thread safe: one thread at a time.
 *
 * @author hal.hildebrand
 */
public final class CameraView {

    /** How far a viewer sees, in world units. */
    public static final float REACH = 200f;
    /** The most entities a viewer gets. */
    public static final int   MOST  = 1000;

    static final int FULL         = 1;
    static final int CHANGES      = 2;
    static final int CROWDED      = 1;
    static final int ESCAPE       = -128;
    static final int HEADER_BYTES = 28;

    private static final int STAYING_BYTES = 7;
    private static final int NEW_BYTES     = 11;
    /** The corner lies this far under the camera along each axis: half of what two bytes hold, and more than {@link #REACH}. */
    private static final int HALF          = 1 << 15;

    private final int   connection;

    /** What the viewer has: the entities in the order it holds them, their positions and what they moved by last. */
    private int   known;
    private int[] numbers;
    private int[] px, py, pz;
    private int[] mx, my, mz;
    private long  tick;
    private long  ticks;
    private boolean started;

    private int[]  inReach = new int[0];
    private byte[] marked  = new byte[0];
    private final ByteBuffer message;

    public CameraView(int connection) {
        this.connection = connection;
        numbers = new int[MOST];
        px = new int[MOST];
        py = new int[MOST];
        pz = new int[MOST];
        mx = new int[MOST];
        my = new int[MOST];
        mz = new int[MOST];
        message = ByteBuffer.allocate(HEADER_BYTES + (MOST + 7) / 8 + STAYING_BYTES * MOST + NEW_BYTES * MOST)
                            .order(ByteOrder.LITTLE_ENDIAN);
    }

    /** The tick of the last message, or -1 before the first. */
    public long tick() {
        return started ? tick : -1L;
    }

    /**
     * The message that brings the viewer to {@code frame} with its camera at {@code camera}. The buffer is this view's and
     * is written again by the next call.
     *
     * @throws IllegalArgumentException if the frame is not of a later tick than the last, or the camera is out of range
     */
    public ByteBuffer update(CameraFrame frame, Point3f camera) {
        if (started && frame.tick() <= tick) {
            throw new IllegalArgumentException("tick " + frame.tick() + " is not after " + tick);
        }
        if (!CameraFrame.inRange(camera)) {
            throw new IllegalArgumentException("camera at " + camera);
        }
        if (marked.length < frame.size) {
            marked = new byte[frame.size + frame.size / 4];
            inReach = new int[marked.length];
        }
        int found = frame.within(camera, REACH, MOST, inReach);
        int sent = Math.min(found, MOST);
        for (int k = 0; k < sent; k++) {
            marked[inReach[k]] = 1;
        }

        int cornerX = CameraFrame.steps(camera.x) - HALF;
        int cornerY = CameraFrame.steps(camera.y) - HALF;
        int cornerZ = CameraFrame.steps(camera.z) - HALF;
        long elapsed = frame.tick() - tick;

        message.clear();
        int bits = HEADER_BYTES;
        int out = bits + (known + 7) / 8;
        Arrays.fill(message.array(), bits, out, (byte) 0);
        int staying = 0;
        for (int k = 0; k < known; k++) {
            int i = frame.find(numbers[k], marked);
            if (i < 0) {
                continue;
            }
            marked[i] = 2;
            message.put(bits + (k >> 3), (byte) (message.get(bits + (k >> 3)) | 1 << (k & 7)));
            int x = frame.sx[i], y = frame.sy[i], z = frame.sz[i];
            long dx = x - px[k] - expected(mx[k], elapsed);
            long dy = y - py[k] - expected(my[k], elapsed);
            long dz = z - pz[k] - expected(mz[k], elapsed);
            if (small(dx) && small(dy) && small(dz)) {
                message.put(out, (byte) dx).put(out + 1, (byte) dy).put(out + 2, (byte) dz);
                out += 3;
            } else {
                message.put(out, (byte) ESCAPE);
                putPosition(out + 1, x - cornerX, y - cornerY, z - cornerZ);
                out += STAYING_BYTES;
            }
            // staying is at most k, so this writes over what has been read.
            keep(staying++, numbers[k], x, y, z, x - px[k], y - py[k], z - pz[k]);
        }
        boolean full = staying == 0;
        if (full) {
            out = bits;
        }
        int before = full ? 0 : known;
        int now = staying;
        for (int j = 0; j < sent; j++) {
            int i = inReach[j];
            boolean isNew = marked[i] == 1;
            marked[i] = 0;
            // Of two that share a number the viewer gets one: it could not tell them apart.
            if (!isNew || frame.hasTwins() && has(frame.numbers[i], now)) {
                continue;
            }
            message.putInt(out, frame.numbers[i]);
            putPosition(out + 4, frame.sx[i] - cornerX, frame.sy[i] - cornerY, frame.sz[i] - cornerZ);
            message.put(out + 10, frame.species[i]);
            out += NEW_BYTES;
            keep(now++, frame.numbers[i], frame.sx[i], frame.sy[i], frame.sz[i], 0, 0, 0);
        }
        message.put(0, (byte) (full ? FULL : CHANGES))
               .put(1, (byte) (found > MOST ? CROWDED : 0))
               .putShort(2, (short) before)
               .putShort(4, (short) (now - staying))
               .putShort(6, (short) 0)
               .putInt(8, connection)
               .putInt(12, (int) frame.tick())
               .putInt(16, cornerX)
               .putInt(20, cornerY)
               .putInt(24, cornerZ);
        known = now;
        tick = frame.tick();
        ticks = elapsed;
        started = true;
        return message.position(0).limit(out);
    }

    /** What an entity that moved by {@code move} over the ticks before the last message moves in {@code elapsed} ticks. */
    private long expected(int move, long elapsed) {
        return move == 0 ? 0 : Math.floorDiv(2L * move * elapsed + ticks, 2L * ticks);
    }

    private static boolean small(long d) {
        return d > ESCAPE && d < 128;
    }

    private boolean has(int number, int count) {
        for (int k = 0; k < count; k++) {
            if (numbers[k] == number) {
                return true;
            }
        }
        return false;
    }

    private void keep(int k, int number, int x, int y, int z, int dx, int dy, int dz) {
        numbers[k] = number;
        px[k] = x;
        py[k] = y;
        pz[k] = z;
        mx[k] = dx;
        my[k] = dy;
        mz[k] = dz;
    }

    private void putPosition(int at, int x, int y, int z) {
        message.putShort(at, (short) x).putShort(at + 2, (short) y).putShort(at + 4, (short) z);
    }
}
