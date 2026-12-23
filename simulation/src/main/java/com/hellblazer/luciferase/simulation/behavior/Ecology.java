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
 * The demo's population rules (Luciferase-rfxk9): what a hunter lives on and when the animals breed. Every rule reads
 * what one animal senses and remembers; none reads a count of the run, and no animal comes from nowhere.
 * <p>
 * Energy is counted in millionths of a full hunter ({@link #FULL_ENERGY}), in whole numbers, so that sums are exact.
 *
 * @param drainSeconds     seconds in which a hunter uses up a full hunter's energy
 * @param torporDrain      the part of that a hunter uses while it senses no prey
 * @param mealEnergy       what a prey taken gives back
 * @param satiatedEnergy   a hunter with this much energy or more does not hunt
 * @param maxEnergy        the most energy a hunter holds
 * @param birthEnergy      a hunter with this much energy or more, and few enough hunters about, has a young one, which
 *                         takes half of its energy
 * @param birthCompany     the most other hunters a hunter may sense and still have a young one
 * @param preyBirthChance  the chance that a prey with no other prey near it has a young one on a tick
 * @param preyBirthCrowd   the number of prey near it at which a prey has none; the chance falls in a straight line to
 *                         nothing there. Near is within four body lengths, or what the prey senses if that is less
 */
public record Ecology(float drainSeconds, float torporDrain, int mealEnergy, int satiatedEnergy, int maxEnergy,
                      int birthEnergy, int birthCompany, float preyBirthChance, int preyBirthCrowd) {

    /** A full hunter's energy. */
    public static final int FULL_ENERGY = 1_000_000;

    /** The demo's rules. */
    public static final Ecology DEFAULT = new Ecology(150.0f, 0.5f, 600_000, 1_500_000, 2_000_000, 1_700_000, 0,
                                                      4.0e-5f, 45);

    public Ecology {
        if (!(drainSeconds > 0) || !(torporDrain >= 0 && torporDrain <= 1)) {
            throw new IllegalArgumentException("drainSeconds must be above 0 and torporDrain 0 to 1, got " + drainSeconds
                                               + " and " + torporDrain);
        }
        if (mealEnergy < 0 || satiatedEnergy < 1 || maxEnergy < satiatedEnergy) {
            throw new IllegalArgumentException("meal " + mealEnergy + ", satiated " + satiatedEnergy + " and maximum "
                                               + maxEnergy + " energies must be 0 or more, 1 or more, and at least satiated");
        }
        // A hunter that could strike and give birth on one tick would do both on an energy the strike had not yet paid.
        if (birthEnergy < satiatedEnergy || birthCompany < 0) {
            throw new IllegalArgumentException("birthEnergy " + birthEnergy + " must be at least satiatedEnergy "
                                               + satiatedEnergy + " and birthCompany " + birthCompany + " at least 0");
        }
        if (!(preyBirthChance >= 0 && preyBirthChance <= 1) || preyBirthCrowd < 1) {
            throw new IllegalArgumentException("preyBirthChance must be 0 to 1 and preyBirthCrowd at least 1, got "
                                               + preyBirthChance + " and " + preyBirthCrowd);
        }
    }

    /** The energy a hunter uses up in a step of {@code deltaTime} seconds. */
    public int drain(float deltaTime) {
        return Math.round(FULL_ENERGY * (deltaTime / drainSeconds));
    }

    /** {@code memory} with a meal eaten. */
    public BehaviourMemory fed(BehaviourMemory memory) {
        return memory.withEnergy(Math.min(maxEnergy, memory.energy() + mealEnergy));
    }
}
