/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;

import java.util.UUID;

/**
 * Immutable snapshot of entity state at migration time.
 * <p>
 * Captures all data needed to restore entity if migration fails (abort/rollback).
 * Used in the ABORT phase to return entity to source bubble.
 * <p>
 * The snapshot carries the whole entity record, not only where the entity is: its velocity, type and sensing
 * radius, the time it was first added, and what its behaviour remembers, so a migration or a rollback puts the
 * entity back as it was (Luciferase-zzhsv, Luciferase-rfxk9). The seven-component constructor makes a snapshot of an
 * entity that has none of these (zero velocity, no type, radius zero, never added, nothing remembered).
 * <p>
 * Example usage:
 * <pre>
 * // During PREPARE: snapshot entity before removal
 * var snapshot = store.getEntitySnapshot(entityId);
 *
 * // During ABORT: restore from snapshot
 * source.addEntity(snapshot);
 * </pre>
 *
 * @param entityId          Entity identifier
 * @param position          Entity position at snapshot time
 * @param content           Entity content (type-erased)
 * @param authorityBubbleId Authority bubble (for epoch tracking)
 * @param epoch             Entity epoch at snapshot time
 * @param version           Entity version within epoch
 * @param timestamp         Snapshot creation timestamp
 * @param velocity          Entity velocity; zero when the entity has none; never null, copied on the way in
 * @param type              Entity type, or {@code null} when none is known
 * @param sensingRadius     The largest distance at which another entity can change this entity's next move;
 *                          zero or positive, NaN and negative are refused
 * @param addedBucket       Simulation time the entity was first added to a bubble; kept when it moves
 * @param memory            What the entity's behaviour carries between ticks; {@code null} is
 *                          {@link BehaviourMemory#NONE}
 * @author hal.hildebrand
 */
public record EntitySnapshot(
    String entityId,
    Point3d position,
    Object content,
    UUID authorityBubbleId,
    long epoch,
    long version,
    long timestamp,
    Vector3f velocity,
    EntityType type,
    float sensingRadius,
    long addedBucket,
    BehaviourMemory memory
) {

    public EntitySnapshot {
        if (!(sensingRadius >= 0f)) {
            throw new IllegalArgumentException("sensingRadius must be zero or positive, got " + sensingRadius);
        }
        velocity = velocity == null ? new Vector3f() : new Vector3f(velocity);
        memory = memory == null ? BehaviourMemory.NONE : memory;
    }

    /** A snapshot of an entity that remembers nothing. */
    public EntitySnapshot(String entityId, Point3d position, Object content, UUID authorityBubbleId, long epoch,
                          long version, long timestamp, Vector3f velocity, EntityType type, float sensingRadius,
                          long addedBucket) {
        this(entityId, position, content, authorityBubbleId, epoch, version, timestamp, velocity, type, sensingRadius,
             addedBucket, BehaviourMemory.NONE);
    }

    /** A snapshot of an entity with zero velocity, no type, sensing radius zero and added at time zero. */
    public EntitySnapshot(String entityId, Point3d position, Object content, UUID authorityBubbleId, long epoch,
                          long version, long timestamp) {
        this(entityId, position, content, authorityBubbleId, epoch, version, timestamp, new Vector3f(), null, 0f, 0L);
    }

    /** The velocity, as a copy: the record is immutable, {@link Vector3f} is not. */
    @Override
    public Vector3f velocity() {
        return new Vector3f(velocity);
    }

    /** True when the snapshot has a velocity, type, sensing radius, added time or memory that the seven-component form cannot hold. */
    public boolean hasMotionState() {
        return velocity.x != 0f || velocity.y != 0f || velocity.z != 0f || type != null || sensingRadius != 0f
               || addedBucket != 0L || !memory.equals(BehaviourMemory.NONE);
    }
}
