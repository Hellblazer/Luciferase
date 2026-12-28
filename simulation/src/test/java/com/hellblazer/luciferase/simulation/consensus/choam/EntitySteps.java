/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;

import javax.vecmath.Point3d;

/**
 * Told of every step a node computes for an entity: {@link EntityHistory} where all nodes share a process, and
 * {@link NodeRecords} where each has its own.
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
interface EntitySteps {

    /**
     * @param version the entity's version in the maps of the node that ran it
     * @param nanos   when the step was computed, from {@link System#nanoTime}
     */
    void step(String entityId, Incarnation by, long version, Point3d begin, Point3d end, long nanos);
}
