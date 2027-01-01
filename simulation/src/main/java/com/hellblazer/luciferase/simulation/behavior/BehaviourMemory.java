/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;

/**
 * What one entity carries from one tick to the next, beyond its position and velocity (Luciferase-rfxk9).
 * <p>
 * It is part of the entity's record ({@code EnhancedBubble.EntityRecord}), so it moves with the entity when its owner
 * changes. Every length of time a behaviour keeps is set in seconds and counted down in ticks of the step it is run at
 * ({@link #ticks(float, float)}), so the picture is the same at any step. A behaviour reads it with {@link Perception#memory()} and replaces it with
 * {@link Perception#remember(BehaviourMemory)}. It is never read from a neighbour: a ghost carries none, so a
 * behaviour that read a neighbour's would depend on which bubble owns that neighbour.
 *
 * @param target   the id of the entity being hunted, or {@code null}
 * @param held     a hunter's ticks on its current target; the speed a prey's second-hand start is making for, 0 for a
 *                 start of its own or none
 * @param effort   a hunter's ticks of chasing not yet rested off; a prey's ticks of startle burst left
 * @param recovery ticks before a hunter may hunt again, or a prey may burst again
 * @param chase    a hunter's ticks on the chase it is in, which leaving one prey for another does not start again;
 *                 0 once it decides on no prey. One whose prey another hunter takes has a chase and no target until it
 *                 next decides
 * @param energy   what a hunter has left to live on, in millionths of a full hunter ({@link Ecology#FULL_ENERGY}); at 0
 *                 it starves. {@link #UNSET_ENERGY} for a prey, and for a hunter that has not been given any yet (an entry
 *                 logged before there was energy, or a new record), which reads as a starting hunter's
 */
public record BehaviourMemory(String target, int held, int effort, int recovery, int chase, int energy) {

    /** The energy of an entity that has none counted: not the same as 0, which is a hunter that has starved. */
    public static final int UNSET_ENERGY = -1;

    /** Nothing remembered: what a new entity has. */
    public static final BehaviourMemory NONE = new BehaviourMemory(null, 0, 0, 0);

    /** A memory of no chase in progress and no energy counted. */
    public BehaviourMemory(String target, int held, int effort, int recovery) {
        this(target, held, effort, recovery, 0, UNSET_ENERGY);
    }

    /** This memory with {@code energy}. */
    public BehaviourMemory withEnergy(int energy) {
        return of(target, held, effort, recovery, chase, energy);
    }

    /** This memory with no target, the chase it is in still running: what a hunter keeps whose prey is gone. */
    public BehaviourMemory withoutTarget() {
        return of(null, 0, effort, recovery, chase, energy);
    }

    /** The ticks of {@code deltaTime} seconds that make up {@code seconds}: at least one. */
    public static int ticks(float seconds, float deltaTime) {
        return Math.max(1, Math.round(seconds / Math.max(deltaTime, 1e-4f)));
    }

    /** {@link #NONE} when every value is its default, so an idle entity holds the shared instance. */
    static BehaviourMemory of(String target, int held, int effort, int recovery) {
        return of(target, held, effort, recovery, 0, UNSET_ENERGY);
    }

    /** As {@link #of(String, int, int, int)}, for a chase {@code chase} ticks old and {@code energy} left. */
    static BehaviourMemory of(String target, int held, int effort, int recovery, int chase, int energy) {
        // Only an entity of before the limit has a longer identifier. It is hunted and not remembered.
        if (target != null && !EntityIdentifiers.fits(target)) {
            target = null;
            held = 0;
        }
        if (target == null && held == 0 && effort == 0 && recovery == 0 && chase == 0 && energy == UNSET_ENERGY) {
            return NONE;
        }
        return new BehaviourMemory(target, held, effort, recovery, chase, energy);
    }
}
