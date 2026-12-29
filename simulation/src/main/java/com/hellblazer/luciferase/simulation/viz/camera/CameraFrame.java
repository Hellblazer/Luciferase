/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.camera;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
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

    private CameraFrame(long tick, Collection<EntityRecord> records) {
        this.tick = tick;
        int n = records.size();
        numbers = new int[n];
        sx = new int[n];
        sy = new int[n];
        sz = new int[n];
        species = new byte[n];
        x = new float[n];
        y = new float[n];
        z = new float[n];
        table = new int[Integer.highestOneBit(Math.max(4, n)) * 4];
        var ids = new String[n];
        int count = 0;
        boolean twin = false;
        for (var record : records) {
            var at = record.position();
            if (!inRange(at)) {
                continue;
            }
            int i = count++;
            ids[i] = record.id();
            numbers[i] = number(record.id());
            x[i] = at.x;
            y[i] = at.y;
            z[i] = at.z;
            sx[i] = steps(at.x);
            sy[i] = steps(at.y);
            sz[i] = steps(at.z);
            species[i] = record.content() instanceof EntityType type ? (byte) type.ordinal() : UNKNOWN;

            // Those that share a number are found in the order of their ids, whatever the order of the records.
            int moving = i;
            int slot = slot(numbers[i]);
            while (table[slot] != 0) {
                int other = table[slot] - 1;
                if (numbers[other] == numbers[i]) {
                    twin = true;
                    if (ids[other].compareTo(ids[moving]) > 0) {
                        table[slot] = moving + 1;
                        moving = other;
                    }
                }
                slot = slot + 1 & table.length - 1;
            }
            table[slot] = moving + 1;
        }
        size = count;
        twins = twin;
    }

    /** The frame of {@code records}, as they are now. An entity that is not at a finite place is left out. */
    public static CameraFrame of(long tick, Collection<EntityRecord> records) {
        return new CameraFrame(tick, records);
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
