/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

/**
 * Every distance and speed of the predator and prey picture, in prey body lengths (Luciferase-rfxk9). The demo page
 * draws a prey about one body length ({@link #BL}) long and a hunter about twice that, so the animals' spacing and
 * pace are set from that and not from the world's size.
 * <p>
 * Distances are in world units and speeds in world units per simulated second. A tick is 0.05 s, so the fastest animal,
 * a hunter in a burst, moves {@code HUNTER_BURST * 0.05}, about 6 units, in a tick.
 */
public final class DemoScale {

    /** A prey's body length, in world units. */
    public static final float BL = 21.0f;

    // ---- the school (three zones, on the nearest NEIGHBOURS prey) ----

    /** A prey pays attention to this many of the prey around it, the nearest. */
    public static final int NEIGHBOURS = 7;

    /** Closer than this a neighbour is pushed away from, before anything else. */
    public static final float REPULSION = 0.7f * BL;

    /** Out to this a neighbour's heading is matched. */
    public static final float ALIGNMENT = 2.0f * BL;

    /** Out to this a neighbour is closed up with. */
    public static final float ATTRACTION = 4.0f * BL;

    // ---- what is sensed ----

    /** A prey sees a hunter, and anything else, this far. */
    public static final float PREY_SENSING = 5.0f * BL;

    /** A hunter sees this far. */
    public static final float HUNTER_SENSING = 7.0f * BL;

    // ---- speeds ----

    public static final float PREY_CRUISE   = 1.5f * BL;
    public static final float PREY_BURST    = 4.5f * BL;
    public static final float HUNTER_CRUISE = 1.75f * BL;
    public static final float HUNTER_BURST  = 5.75f * BL;

    /** The prey's change of speed in one tick when not bursting. */
    public static final float PREY_THRUST = 2.0f;

    /** The hunter's change of speed in one tick when not bursting. */
    public static final float HUNTER_THRUST = 2.0f;

    private DemoScale() {
    }
}
