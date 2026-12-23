/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.Objects;

/**
 * The state of an entity that a move carries, and that the ownership map keeps (RDR-025, "The transaction"): position,
 * velocity, type, sensing radius, the bucket the entity was added in, and its behaviour memory. These are the only
 * fields the target starts from. Entity content is not among them.
 *
 * @param position      where the entity stands, never null
 * @param velocity      null reads as zero
 * @param type          null when none is known
 * @param sensingRadius the largest distance at which another entity can change this entity's next move
 * @param addedBucket   the simulation time the entity was first added
 * @param memory        null reads as {@link BehaviourMemory#NONE}
 */
public record EntityState(Point3d position, Vector3f velocity, EntityType type, float sensingRadius, long addedBucket,
                          BehaviourMemory memory) {

    public EntityState {
        position = new Point3d(Objects.requireNonNull(position, "position"));
        velocity = velocity == null ? new Vector3f() : new Vector3f(velocity);
        memory = memory == null ? BehaviourMemory.NONE : memory;
    }

    /** The position, as a copy. */
    @Override
    public Point3d position() {
        return new Point3d(position);
    }

    /** The velocity, as a copy. */
    @Override
    public Vector3f velocity() {
        return new Vector3f(velocity);
    }
}
