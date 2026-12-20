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

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;

/**
 * Entity-store operations a {@link BubbleReference} may expose to the cross-process migration
 * 2PC state machine: removing/adding entities, snapshotting current state, and reporting
 * reachability. The migration coordinator drives these operations directly during PREPARE/COMMIT/ABORT,
 * and requires both bubbles of a migration to implement them: a bubble that does not has no entity store in
 * this process, and the migration fails with {@code NO_ENTITY_STORE} before anything is touched
 * (Luciferase-jv5rh). {@link LocalBubbleReference} is the implementor for a bubble in this process; a remote
 * bubble has none until a remote 2PC participant exists (Luciferase-ut59r). {@link MigrationRecovery} uses the
 * same interface to settle transactions the WAL left open.
 * <p>
 * This is a production interface and intentionally contains NO timing/sleep hooks — test
 * doubles that need to simulate latency add that behavior in the test source tree
 * (Luciferase-0frcy.111). Previously this seam lived in a type named {@code TestableEntityStore}
 * carrying a {@code default simulateDelay()} that called {@link Thread#sleep(long)} from the
 * production tree, which could block a simulation thread under PrimeMover.
 *
 * @author hal.hildebrand
 */
public interface EntityStoreOperations {

    /**
     * Remove an entity from this store.
     *
     * @param entityId Entity identifier
     * @return true if removed successfully, false if failed
     */
    boolean removeEntity(String entityId);

    /**
     * Add an entity to this store.
     *
     * @param snapshot Entity snapshot to add
     * @return true if added successfully, false if failed
     */
    boolean addEntity(EntitySnapshot snapshot);

    /**
     * Capture a snapshot of an entity's current state from this store (Luciferase-x8pwi).
     * <p>
     * Used by the migration PREPARE phase to capture the entity's real position, content,
     * epoch, and version <em>before</em> the entity is removed, so that an aborted migration
     * can restore the exact original state rather than fabricated data.
     *
     * @param entityId Entity identifier
     * @return the entity's current snapshot, or {@code null} if this store does not hold the entity or
     *         does not track the entity's full state. A {@code null} does not say which: use {@link #holding}
     *         to decide whether the entity is in this store
     */
    default EntitySnapshot getEntitySnapshot(String entityId) {
        return null;
    }

    /** What a store can say about one entity. */
    enum Holding {
        /** The store holds the entity. */
        HELD,
        /** The store tracks its entities and does not hold this one. */
        NOT_HELD,
        /** The store cannot say. Never read it as {@link #NOT_HELD}: the answer decides whether an entity is re-added. */
        UNKNOWN
    }

    /**
     * Whether this store holds the entity (Luciferase-jv5rh). The coordinator uses it after a remove or an add
     * that threw, and {@link MigrationRecovery} uses it on every local store. The default answers HELD when
     * {@link #getEntitySnapshot} returns a snapshot and UNKNOWN when it returns {@code null}, because a
     * {@code null} snapshot may mean a store that does not track state; a store that does track which entities it
     * holds overrides this and answers NOT_HELD. May throw when the store cannot be reached; callers treat that
     * as UNKNOWN.
     *
     * @param entityId Entity identifier
     * @return HELD, NOT_HELD or UNKNOWN
     */
    default Holding holding(String entityId) {
        return getEntitySnapshot(entityId) != null ? Holding.HELD : Holding.UNKNOWN;
    }

    /**
     * The in-process bubble whose entity set this store is, or {@code null} when there is none (a remote bubble, or
     * a store that is not a bubble). The coordinator and {@link MigrationRecovery} hold this bubble's
     * {@linkplain EnhancedBubble#getMutationLock() mutation lock}, through
     * {@link com.hellblazer.luciferase.simulation.bubble.MutationLocks}, around the removes, adds and holder checks
     * that must not interleave with a grid migration, a split or a merge of the same entity (Luciferase-jv5rh).
     *
     * @return the bubble to lock, or {@code null}
     */
    default EnhancedBubble mutationScope() {
        return null;
    }

    /**
     * Check if this store is reachable (simulates network connectivity).
     *
     * @return true if reachable, false if unreachable/partitioned
     */
    boolean isReachable();
}
