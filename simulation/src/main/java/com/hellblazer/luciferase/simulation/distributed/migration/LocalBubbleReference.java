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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.von.Bubble;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Reference to a bubble in the local process.
 * <p>
 * Wraps a Bubble instance and delegates method calls directly.
 * No network communication required.
 * <p>
 * It is the entity store of a local bubble for the cross-process migration 2PC ({@link EntityStoreOperations}):
 * the entity leaves and arrives as its whole record, so a migration, and the rollback of one, keep the
 * entity's velocity, type, sensing radius and the time it was added (Luciferase-jv5rh, Luciferase-zzhsv).
 * <p>
 * Thread-safe: delegates to thread-safe Bubble.
 *
 * @author hal.hildebrand
 */
public class LocalBubbleReference implements BubbleReference, EntityStoreOperations {

    private static final Logger log = LoggerFactory.getLogger(LocalBubbleReference.class);

    private final Bubble bubble;
    private final Clock  clock;

    /**
     * Create a reference to a local bubble.
     *
     * @param bubble Bubble instance to wrap
     * @throws NullPointerException if bubble is null
     */
    public LocalBubbleReference(Bubble bubble) {
        this(bubble, Clock.system());
    }

    /**
     * Create a reference to a local bubble whose snapshots are stamped by {@code clock}.
     *
     * @param bubble Bubble instance to wrap
     * @param clock  Clock for the snapshot time stamp
     * @throws NullPointerException if either is null
     */
    public LocalBubbleReference(Bubble bubble, Clock clock) {
        this.bubble = Objects.requireNonNull(bubble, "Bubble cannot be null");
        this.clock = Objects.requireNonNull(clock, "Clock cannot be null");
    }

    @Override
    public boolean isLocal() {
        return true;
    }

    @Override
    public LocalBubbleReference asLocal() {
        return this;
    }

    @Override
    public RemoteBubbleProxy asRemote() {
        throw new IllegalStateException("Cannot cast LocalBubbleReference to RemoteBubbleProxy");
    }

    @Override
    public UUID getBubbleId() {
        return bubble.id();
    }

    @Override
    public Point3d getPosition() {
        return bubble.position();
    }

    @Override
    public Set<UUID> getNeighbors() {
        return bubble.neighbors();
    }

    /**
     * Get the wrapped Bubble instance.
     *
     * @return Bubble
     */
    public Bubble getBubble() {
        return bubble;
    }

    // ---- EntityStoreOperations: the 2PC's view of this bubble's entity store ----

    /**
     * Take the entity out of the bubble.
     *
     * @return true if the bubble held it
     */
    @Override
    public boolean removeEntity(String entityId) {
        return bubble.takeRecord(entityId) != null;
    }

    /**
     * Put the snapshot's whole record into the bubble.
     *
     * @return false when the snapshot has no position (an identity-only snapshot cannot be placed) or the
     *         bubble already holds the id (ownership is exclusive, a second copy is refused); true otherwise
     */
    @Override
    public boolean addEntity(EntitySnapshot snapshot) {
        if (snapshot.position() == null) {
            log.error("Cannot add entity {} to bubble {}: the snapshot has no position", snapshot.entityId(),
                      bubble.id());
            return false;
        }
        var position = new Point3f((float) snapshot.position().x, (float) snapshot.position().y,
                                   (float) snapshot.position().z);
        try {
            bubble.putRecord(new EnhancedBubble.EntityRecord(snapshot.entityId(), position, snapshot.content(),
                                                             snapshot.addedBucket(), snapshot.velocity(),
                                                             snapshot.type(), snapshot.sensingRadius(),
                                                             snapshot.memory()));
            return true;
        } catch (IllegalStateException e) {
            log.error("Bubble {} refused entity {}: {}", bubble.id(), snapshot.entityId(), e.getMessage());
            return false;
        }
    }

    /**
     * The entity's record as the bubble holds it, or {@code null} when the bubble does not hold the entity.
     */
    @Override
    public EntitySnapshot getEntitySnapshot(String entityId) {
        if (!bubble.hasEntity(entityId)) {
            return null;
        }
        for (var record : bubble.getAllEntityRecords()) {
            if (record.id().equals(entityId)) {
                var p = record.position();
                return new EntitySnapshot(entityId, new Point3d(p.x, p.y, p.z), record.content(), bubble.id(), 0L, 0L,
                                          clock.currentTimeMillis(), record.velocity(), record.type(),
                                          record.sensingRadius(), record.addedBucket(), record.memory());
            }
        }
        return null;
    }

    /** A local bubble knows which entities it holds, so a miss is NOT_HELD, not UNKNOWN. */
    @Override
    public Holding holding(String entityId) {
        return bubble.hasEntity(entityId) ? Holding.HELD : Holding.NOT_HELD;
    }

    /** The wrapped bubble: a cross-process commit or a recovery rebuild holds its mutation lock. */
    @Override
    public EnhancedBubble mutationScope() {
        return bubble;
    }

    /** A bubble in this process is always reachable. */
    @Override
    public boolean isReachable() {
        return true;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        var that = (LocalBubbleReference) o;
        return Objects.equals(bubble.id(), that.bubble.id());
    }

    @Override
    public int hashCode() {
        return Objects.hash(bubble.id());
    }

    @Override
    public String toString() {
        return "LocalBubbleReference{bubbleId=" + bubble.id() + "}";
    }
}
