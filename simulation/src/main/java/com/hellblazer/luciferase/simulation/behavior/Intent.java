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
 * What a behaviour would have the world do (Luciferase-rfxk9). A behaviour never changes the world: it records an
 * intent beside its memory ({@link Perception#intend(Intent)}), and whoever runs the tick decides what comes of it once
 * every entity has decided, so that no decision depends on the order the entities were visited in.
 */
public sealed interface Intent {

    /**
     * A hunter has reached its prey. One hunter takes a prey: of those that strike it on a tick, the one with the lowest
     * id. The behaviour remembers itself as having taken it ({@link Perception#remember}), and {@code missed} is what it
     * remembers if it has not.
     *
     * @param preyId the prey struck
     * @param missed what the hunter remembers if another takes the prey: still on it, and not sated
     */
    record Strike(String preyId, BehaviourMemory missed) implements Intent {}

    /** The animal has a young one ({@link Offspring}), unless it is taken or starves on this tick. */
    record Birth() implements Intent {}
}
