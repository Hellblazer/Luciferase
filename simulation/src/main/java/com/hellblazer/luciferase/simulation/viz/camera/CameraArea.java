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
 * The part of the world that the viewers of one camera server see, which it asks other machines for: the balls around
 * their cameras. A camera counts as at the nearest point of a grid of {@link #GRID} units, so close viewers share a ball
 * and the area stays the same while a camera moves less than that. Immutable.
 *
 * @author hal.hildebrand
 */
final class CameraArea {

    static final int   GRID = 32;
    /** What a viewer sees, how far its camera can be from its point of the grid, and a little for the way there. */
    static final float REACH = CameraView.REACH + 28 + 12;
    static final CameraArea NONE = new CameraArea(new int[0]);

    /** x, y and z of each centre, in grid steps; in order and without repetition. */
    private final int[] centres;

    private CameraArea(int[] centres) {
        this.centres = centres;
    }

    static CameraArea around(Iterable<Point3f> cameras) {
        var points = new java.util.TreeSet<int[]>(Arrays::compare);
        for (var at : cameras) {
            points.add(new int[] { Math.round(at.x / GRID), Math.round(at.y / GRID), Math.round(at.z / GRID) });
        }
        return points.isEmpty() ? NONE : new CameraArea(points.stream().flatMapToInt(Arrays::stream).toArray());
    }

    boolean isEmpty() {
        return centres.length == 0;
    }

    boolean contains(float x, float y, float z) {
        for (int i = 0; i < centres.length; i += 3) {
            float dx = x - centres[i] * (float) GRID, dy = y - centres[i + 1] * (float) GRID, dz = z - centres[i + 2] * (float) GRID;
            if (dx * dx + dy * dy + dz * dz <= REACH * REACH) {
                return true;
            }
        }
        return false;
    }

    /** Whether all of it is further than {@code far} from the machine's regions. */
    boolean isFar(CameraMap map, String machine, float far) {
        for (int i = 0; i < centres.length; i += 3) {
            if (map.distance(machine, new Point3f(centres[i] * (float) GRID, centres[i + 1] * (float) GRID, centres[i + 2] * (float) GRID)) <= REACH + far) {
                return false;
            }
        }
        return true;
    }

    /** Little-endian: how many centres, then x, y and z of each. */
    ByteBuffer write() {
        var out = ByteBuffer.allocate(4 + 4 * centres.length).order(ByteOrder.LITTLE_ENDIAN).putInt(centres.length / 3);
        for (int c : centres) {
            out.putInt(c);
        }
        return out.flip();
    }

    /** Reads the centres, which come after their number. */
    static CameraArea read(ByteBuffer in) {
        var centres = new int[in.remaining() / 4];
        in.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(centres);
        return centres.length == 0 ? NONE : new CameraArea(centres);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CameraArea other && Arrays.equals(centres, other.centres);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(centres);
    }
}
