/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;

import javax.vecmath.Point3d;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The entities of an {@link OwnershipNode}: what they are and how they move. The node says which of them may run, takes
 * them from here when they go to another node, and puts those here that come.
 * <p>
 * The node calls this under its log's lock only, so an implementation needs no lock of its own for what no other thread
 * uses. None of the methods calls the node, but for the {@link Turn} within {@link #step}. What one of them throws ends
 * the tick, or fails the node if a block was being applied.
 *
 * @author hal.hildebrand
 */
public interface NodeWorld {

    /**
     * What came of a step.
     *
     * @param ran     where each entity is that has run, also if it stands where it stood. One that is left out has not run
     * @param removed the entities that are to leave the world. None of them runs any more, and {@link #drop} is called
     *                for each once it has left. That takes until the log has decided it if the entity ever changed nodes.
     *                The node asks the log again until then. One that goes to another node before the log has been asked,
     *                because it may not run here, lives on there
     */
    record Step(Map<String, Point3d> ran, Set<String> removed) {
        public Step {
            Objects.requireNonNull(ran, "ran");
            Objects.requireNonNull(removed, "removed");
        }
    }

    /** What the world may ask the node while it makes a step, and not later. */
    interface Turn {

        /** The regions whose entities the node may run now. */
        Set<UUID> regions();

        /** All regions of the world, each with its cell and the node that hosts it by this node's maps. Empty until the log is open. */
        List<PlacementEntry> placement();

        /** The members of the node's present view, itself included: one that has stopped is left out after a while. */
        Set<Digest> members();

        /**
         * Whether the entity may go on by this distance. One that may not stands still: it does nothing, and nothing may
         * be done to it. The last answer for an entity counts, and it has to be asked for with the distance that the
         * entity then goes.
         */
        boolean mayRun(String entityId, double distance);

        /**
         * A new entity. {@link #put} is not called for it.
         *
         * @param parent an entity that is here, or null. If the place is in no region that the node has now, the new one
         *               counts to the region of its parent, as if it had walked out of it
         * @return its identifier, or nothing if there is no region for it
         */
        Optional<String> create(EntityState state, String parent);
    }

    /** Has the entities go on for this many seconds; 0 if they are to stand still. */
    Step step(double seconds, Turn turn);

    /**
     * All that another node needs to go on with the entity.
     *
     * @param entityId of one that is here: created or put, and not dropped
     */
    EntityState state(String entityId);

    /** The entity is here from now on, in this state. It may be here already, and then goes on from this one. */
    void put(String entityId, EntityState state);

    /**
     * The entity is no longer here.
     *
     * @param to the node that has it from now on. Nothing if it has left the world, or if the log has ended this node's
     *           run: others go on then with what the node had, each with a part, and it is not known here which
     */
    void drop(String entityId, Optional<Digest> to);

    /**
     * How far the world has gone, in the steps by which its entities count what they remember; a save has it. 0 for a
     * world whose entities do not.
     */
    default long tick() {
        return 0;
    }

    /** The world begins from a save, and goes on after this tick, the highest of the nodes it was saved on. */
    default void begin(long tick) {
    }

    /** The cell of the place, at the level of the regions' cells or a finer one: the node looks for the region above it. */
    TetreeKey<?> cellAt(Point3d position);
}
