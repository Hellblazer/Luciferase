/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;

/**
 * Where every entity is at the end of one tick, laid out for {@link CameraView}s to search. Immutable, so any number of
 * threads may read it while the simulation goes on.
 * <p>
 * An entity goes by a number of four bytes in place of its id: a hash of the id, so every machine gives it the same one
 * without asking. Two entities can share a number; the chance that two of 500 in view do is about 1 in 30,000.
 *
 * @author hal.hildebrand
 */
public final class CameraFrame {

    /** Steps to a world unit in what is sent: positions are whole numbers of these. */
    static final int   STEPS     = 64;
    /** Further from the origin than this along an axis, an entity is left out and a camera is refused. */
    static final float MAX_COORD = 1e7f;
    /** The species of an entity whose content is no {@link EntityType}. */
    static final byte  UNKNOWN   = (byte) 0xff;
    static final int   HEADER_BYTES = 12;
    static final int   ENTITY_BYTES = 17;

    final int     size;
    final int[]   numbers;
    /** The positions, in {@link #STEPS}. */
    final int[]   sx;
    final int[]   sy;
    final int[]   sz;
    final byte[]  species;
    private final long    tick;
    private final float[] x;
    private final float[] y;
    private final float[] z;
    /** By a hash of the number: the index of an entity plus one, 0 where there is none. Open addressing. */
    private final int[]   table;
    private final boolean twins;

    /**
     * The first {@code size} entries of the arrays, which it keeps. Those that share a number are found in the order of their
     * {@code ids}, whatever the order of the entries; without {@code ids} the entries are in that order already.
     */
    private CameraFrame(long tick, int size, int[] numbers, float[] x, float[] y, float[] z, byte[] species, String[] ids) {
        this.tick = tick;
        this.size = size;
        this.numbers = numbers;
        this.x = x;
        this.y = y;
        this.z = z;
        this.species = species;
        table = new int[Integer.highestOneBit(Math.max(4, size)) * 4];
        boolean twin = false;
        for (int i = 0; i < size; i++) {
            int slot = slot(numbers[i]);
            while (table[slot] != 0) {
                int other = table[slot] - 1;
                if (numbers[other] == numbers[i]) {
                    twin = true;
                    if (ids != null && ids[other].compareTo(ids[i]) > 0) {
                        swap(other, i, ids);
                    }
                }
                slot = slot + 1 & table.length - 1;
            }
            table[slot] = i + 1;
        }
        twins = twin;
        sx = new int[size];
        sy = new int[size];
        sz = new int[size];
        for (int i = 0; i < size; i++) {
            sx[i] = steps(x[i]);
            sy[i] = steps(y[i]);
            sz[i] = steps(z[i]);
        }
    }

    /** Exchanges two entities that share a number. */
    private void swap(int i, int j, String[] ids) {
        float fx = x[i], fy = y[i], fz = z[i];
        x[i] = x[j];
        y[i] = y[j];
        z[i] = z[j];
        x[j] = fx;
        y[j] = fy;
        z[j] = fz;
        byte kind = species[i];
        species[i] = species[j];
        species[j] = kind;
        var id = ids[i];
        ids[i] = ids[j];
        ids[j] = id;
    }

    /** The frame of {@code records}, as they are now. An entity that is not at a finite place is left out. */
    public static CameraFrame of(long tick, Collection<EntityRecord> records) {
        int n = records.size();
        var numbers = new int[n];
        var x = new float[n];
        var y = new float[n];
        var z = new float[n];
        var species = new byte[n];
        var ids = new String[n];
        int size = 0;
        for (var record : records) {
            var at = record.position();
            if (!inRange(at)) {
                continue;
            }
            int i = size++;
            ids[i] = record.id();
            numbers[i] = number(record.id());
            x[i] = at.x;
            y[i] = at.y;
            z[i] = at.z;
            species[i] = record.content() instanceof EntityType type ? (byte) type.ordinal() : UNKNOWN;
        }
        return new CameraFrame(tick, size, numbers, x, y, z, species, ids);
    }

    /** The frame of all that is in {@code bubbles} now. Call it from the thread that moves the entities, between ticks. */
    public static CameraFrame ofBubbles(long tick, Collection<EnhancedBubble> bubbles) {
        var records = new ArrayList<EntityRecord>();
        for (var bubble : bubbles) {
            records.addAll(bubble.getAllEntityRecords());
        }
        return of(tick, records);
    }

    /** How many bytes {@link #write} takes. */
    int bytes() {
        return HEADER_BYTES + ENTITY_BYTES * size;
    }

    /**
     * Puts the frame into {@code out}, little-endian: the tick (8 bytes) and the number of entities (4), then for all of them
     * the numbers, the x, the y and the z coordinates (4 bytes each) and the species (1).
     */
    void write(ByteBuffer out) {
        out.order(ByteOrder.LITTLE_ENDIAN).putLong(tick).putInt(size);
        out.asIntBuffer().put(numbers, 0, size);
        out.position(out.position() + 4 * size);
        for (var axis : new float[][] { x, y, z }) {
            out.asFloatBuffer().put(axis, 0, size);
            out.position(out.position() + 4 * size);
        }
        out.put(species, 0, size);
    }

    /** The number of entities in the frame whose first {@link #HEADER_BYTES} {@code header} holds. */
    static int entities(ByteBuffer header) {
        return header.order(ByteOrder.LITTLE_ENDIAN).getInt(header.position() + 8);
    }

    /** Reads what {@link #write} put. */
    static CameraFrame read(ByteBuffer in) {
        in.order(ByteOrder.LITTLE_ENDIAN);
        long tick = in.getLong();
        int size = in.getInt();
        var numbers = new int[size];
        in.asIntBuffer().get(numbers);
        in.position(in.position() + 4 * size);
        var axes = new float[3][size];
        for (var axis : axes) {
            in.asFloatBuffer().get(axis);
            in.position(in.position() + 4 * size);
        }
        var species = new byte[size];
        in.get(species);
        return new CameraFrame(tick, size, numbers, axes[0], axes[1], axes[2], species, null);
    }

    /** The entities that are in {@code area}. */
    CameraFrame in(CameraArea area) {
        var kept = new int[size];
        int n = 0;
        for (int i = 0; i < size; i++) {
            if (area.contains(x[i], y[i], z[i])) {
                kept[n++] = i;
            }
        }
        return join(tick, new CameraFrame[] { this }, new int[][] { Arrays.copyOf(kept, n) });
    }

    /** One frame of the entities of several: of each of the {@code frames} those at its {@code indices}. */
    static CameraFrame join(long tick, CameraFrame[] frames, int[][] indices) {
        int size = 0;
        for (var of : indices) {
            size += of.length;
        }
        var numbers = new int[size];
        var axes = new float[3][size];
        var species = new byte[size];
        int n = 0;
        for (int f = 0; f < frames.length; f++) {
            var frame = frames[f];
            for (int i : indices[f]) {
                numbers[n] = frame.numbers[i];
                axes[0][n] = frame.x[i];
                axes[1][n] = frame.y[i];
                axes[2][n] = frame.z[i];
                species[n++] = frame.species[i];
            }
        }
        return new CameraFrame(tick, size, numbers, axes[0], axes[1], axes[2], species, null);
    }

    /** An entity with {@code number}, or -1. */
    int find(int number) {
        for (int slot = slot(number); table[slot] != 0; slot = slot + 1 & table.length - 1) {
            if (numbers[table[slot] - 1] == number) {
                return table[slot] - 1;
            }
        }
        return -1;
    }

    Point3f position(int i) {
        return new Point3f(x[i], y[i], z[i]);
    }

    /** The number an entity goes by: the 32-bit FNV-1a hash of its id's characters, its bits then mixed. */
    public static int number(String id) {
        int h = 0x811c9dc5;
        for (int i = 0; i < id.length(); i++) {
            h = (h ^ id.charAt(i)) * 0x01000193;
        }
        h = (h ^ h >>> 16) * 0x85ebca6b;
        h = (h ^ h >>> 13) * 0xc2b2ae35;
        return h ^ h >>> 16;
    }

    static boolean inRange(Point3f p) {
        // Written so that NaN is not in range
        return Math.abs(p.x) <= MAX_COORD && Math.abs(p.y) <= MAX_COORD && Math.abs(p.z) <= MAX_COORD;
    }

    static int steps(float v) {
        return (int) Math.round((double) v * STEPS);
    }

    public long tick() {
        return tick;
    }

    /**
     * Collects in {@code into}, which holds at least {@link #size}, the entities no further than {@code reach} from
     * {@code center}; of more than {@code most} of them the nearest, a tie going to the one that comes first. In the order
     * of the frame. Returns how many are in reach, which is more than were collected when there were too many.
     */
    int within(Point3f center, float reach, int most, int[] into) {
        float cx = center.x, cy = center.y, cz = center.z;
        float reachSq = reach * reach;
        int found = 0;
        for (int i = 0; i < size; i++) {
            float dx = x[i] - cx, dy = y[i] - cy, dz = z[i] - cz;
            if (dx * dx + dy * dy + dz * dz <= reachSq) {
                into[found++] = i;
            }
        }
        if (found > most) {
            var nearest = new long[found];
            for (int k = 0; k < found; k++) {
                int i = into[k];
                float dx = x[i] - cx, dy = y[i] - cy, dz = z[i] - cz;
                nearest[k] = (long) Float.floatToRawIntBits(dx * dx + dy * dy + dz * dz) << 32 | i;
            }
            Arrays.sort(nearest);
            for (int k = 0; k < most; k++) {
                into[k] = (int) nearest[k];
            }
            Arrays.sort(into, 0, most);
        }
        return found;
    }

    /** The first entity with {@code number} that {@code marked} holds a one for, or -1. */
    int find(int number, byte[] marked) {
        for (int slot = slot(number); table[slot] != 0; slot = slot + 1 & table.length - 1) {
            int i = table[slot] - 1;
            if (numbers[i] == number && marked[i] == 1) {
                return i;
            }
        }
        return -1;
    }

    /** True when some two entities share a number. */
    boolean hasTwins() {
        return twins;
    }

    private int slot(int number) {
        return number & table.length - 1;
    }
}
