/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * The walls of a world whose lower corner may be anywhere and whose upper faces belong to no cell: an animal is kept
 * inside them, and turned back at them.
 */
public final class Walls {

    /** How far inside a wall an animal that reached it is put. */
    public static final float EPSILON = 0.01f;

    private Walls() {
    }

    /**
     * The largest coordinate an entity may have. It is strictly below the world's edge at every world size: the cells
     * own {@code [0,worldMax)} and nothing owns a point on an upper face. From a world of 2^19 up,
     * {@code worldMax - EPSILON} rounds back to {@code worldMax} in float, so the next float below the edge is the bound
     * there.
     */
    public static float innerMax(float worldMax) {
        return Math.min(worldMax - EPSILON, Math.nextDown(worldMax));
    }

    /**
     * A coordinate below {@code worldMin + EPSILON} or above {@link #innerMax innerMax(worldMax)} is put on that bound
     * and its velocity component made to point back into the world.
     */
    public static void reflect(Point3f p, Vector3f v, float worldMin, float worldMax) {
        float lo = worldMin + EPSILON;
        float hi = innerMax(worldMax);
        if (p.x < lo) { p.x = lo; v.x = Math.abs(v.x); } else if (p.x > hi) { p.x = hi; v.x = -Math.abs(v.x); }
        if (p.y < lo) { p.y = lo; v.y = Math.abs(v.y); } else if (p.y > hi) { p.y = hi; v.y = -Math.abs(v.y); }
        if (p.z < lo) { p.z = lo; v.z = Math.abs(v.z); } else if (p.z > hi) { p.z = hi; v.z = -Math.abs(v.z); }
    }
}
