/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;

import javax.vecmath.Point3d;

/**
 * Told of every step a node computes for an entity, and of what the log says of its moves: {@link EntityHistory} where all nodes share a process, and
 * {@link NodeRecords} where each has its own.
 *
 * @author hal.hildebrand
 */
interface EntitySteps {

    /**
     * @param version the entity's version in the maps of the node that ran it
     * @param nanos   when the step was computed, from {@link System#nanoTime}
     */
    void step(String entityId, Incarnation by, long version, Point3d begin, Point3d end, long nanos);

    /**
     * The node applied a move.
     *
     * @param version  the entity's version after it
     * @param snapshot where the entity was when the move was proposed
     * @param awaited  whether the log waits for the entity's state from then on
     */
    void moved(String entityId, long version, Point3d snapshot, boolean awaited);

    /**
     * The node applied an arrival or a release: the log no longer waits for the state.
     *
     * @param version  the version for which the state was awaited
     * @param released whether that is because the source has lost it
     */
    void settled(String entityId, long version, boolean released);

    /** The node has stopped the entity, and that one goes on with it at the same version: its region was given away. */
    default void given(String entityId, Incarnation by, long version, Digest to, long nanos) {
    }

    /** From here on this run is that of the incarnation. */
    default void opened(Incarnation by, long run) {
    }

    /**
     * The node applied the end of a run, its node being evicted or having begun another: others may go on with what it
     * had. Nodes that make no backups do not say so.
     */
    default void over(Digest node, long run) {
    }
}
