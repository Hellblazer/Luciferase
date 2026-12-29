/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * May the node run this entity, and if not, why? (RDR-025, "What at most one owner means" and "Phase 2".)
 * <p>
 * To run an entity is to compute its behaviour, move it, or let anything act on it. A node asks about the entities
 * its stores hold. It deletes an entity from a store when it applies a move that gives it to another node, or a
 * removal of an entity it owns; the rule does not stand in for that.
 * <p>
 * A move that waits for the log does not stop the entity: the source runs it until it applies the decision. Then the
 * rule stops it there, since the map names another owner, and lets it run at that owner once its state has come
 * ({@link HandoverStates}) or a release has been applied.
 */
public final class RunRule {

    public enum Verdict {
        RUN,
        /**
         * The node's run is not open: the batch that opens it is not applied yet, or a late opening has closed it. It
         * must not act on a half-replayed log, or on entities that the log no longer holds it to.
         */
        NOT_OPENED,
        /** The node's lease is over ({@link Lease}): the others may have given it up. It sends nothing either. */
        NO_LEASE,
        /** The world is being loaded: some region does not have its entities from the save yet, or no backup has them. */
        LOADING,
        /** The world stands still after its last save ({@link Batch.Mark#STOP}). */
        STANDING,
        /** The identifier repeats another node's, or this node has rejected it before. */
        REJECTED_IDENTIFIER,
        /** The map names another owner, or the entity is not in the map and this node did not create it. */
        OTHER_OWNER,
        /** The map holds a tombstone: the entity has no owner. */
        REMOVED,
        /** This node has the padding mark. */
        PADDING,
        /** The map waits for the state of the entity or of its region, and this node, the owner, does not have it. */
        AWAITED,
        /**
         * The entity is to leave the world: a removal at its current version waits for the log, or its source removed it
         * while the move to this node was undecided.
         */
        REMOVING,
        /** A move of the entity waits for the log, and the entity stands as far outside its region as it may go. */
        AT_LIMIT,
        /**
         * The node's run does not host the region that holds the entity, or the one where the map has it. After a restart
         * that is so until the log has given the node's earlier run's regions to the present one ({@link Takeovers}).
         */
        NOT_HOST
    }

    /**
     * What a node knows that does not differ from entity to entity.
     *
     * @param hasLog   whether the world has a log; a world without one transfers nothing
     * @param self     the node's member digest
     * @param maps     the two maps
     * @param outbox   the node's run and its undecided batches
     * @param states   the states of entities that it has received, and those it holds for sending
     * @param regions  the same for regions
     * @param rejected identifiers this node has rejected
     * @param leased   whether the node holds its lease now, by the same maps ({@link Lease#held})
     */
    public record NodeView(boolean hasLog, Digest self, OwnershipMaps maps, Outbox outbox, HandoverStates states,
                           RegionStates regions, Set<String> rejected, boolean leased) {
        public NodeView {
            Objects.requireNonNull(self, "self");
            Objects.requireNonNull(maps, "maps");
            Objects.requireNonNull(outbox, "outbox");
            Objects.requireNonNull(states, "states");
            Objects.requireNonNull(regions, "regions");
            Objects.requireNonNull(rejected, "rejected");
        }
    }

    private RunRule() {
    }

    /**
     * @param entityId    the entity
     * @param createdHere whether this run created it, or got it with its region before it ever moved
     *                    ({@link CreatedEntities})
     * @param cell        the cell of the bubble that holds it, in the region that it stands in
     * @param atLimit     whether its next step would take it past the distance limit. That stops it only while a move of
     *                    it is undecided
     */
    public static Verdict mayRun(String entityId, boolean createdHere, TetreeKey<?> cell, boolean atLimit,
                                 NodeView node) {
        if (!node.hasLog()) {
            return Verdict.RUN;
        }
        if (!node.outbox().isOpen(node.self(), node.maps())) {
            return Verdict.NOT_OPENED;
        }
        if (!node.leased()) {
            return Verdict.NO_LEASE;
        }
        if (node.maps().isLoading()) {
            return Verdict.LOADING;
        }
        if (node.maps().isStanding()) {
            return Verdict.STANDING;
        }
        var ownership = node.maps().ownership();
        var entry = ownership.owned(entityId).orElse(null);
        if (entry == null || !entry.owner().equals(node.self())) {
            // The map does not name this node: only its own never-moved entity is left to it.
            if (identifierRepeats(entityId, createdHere, node.self(), node.maps())) {
                return Verdict.REJECTED_IDENTIFIER;
            }
            if (entry != null) {
                return Verdict.OTHER_OWNER;
            }
            if (ownership.tombstone(entityId).isPresent()) {
                return Verdict.REMOVED;
            }
            if (!createdHere) {
                return Verdict.OTHER_OWNER;
            }
            if (node.rejected().contains(entityId)) {
                return Verdict.REJECTED_IDENTIFIER;
            }
        }
        if (ownership.isPadding(node.self())) {
            return Verdict.PADDING;
        }
        long version = entry != null ? entry.version() : ownership.version(entityId);
        if (node.outbox().freezes(entityId, version, node.maps()) || node.states().removed(entityId)
            || node.regions().removed(entityId)) {
            return Verdict.REMOVING;
        }
        // It may stand in another region of this node than the map has it in: that needs no entry in the log.
        var region = node.maps().placement().covering(cell).map(PlacementEntry::bubble).orElse(null);
        if (!hosts(region, node) || entry != null && !hosts(entry.bubble(), node)) {
            return Verdict.NOT_HOST;
        }
        if (!has(region, node) || entry != null && !has(entry.bubble(), node)
            || entry != null && entry.awaited() != null && !node.states().arrived(entityId, entry.awaited())) {
            return Verdict.AWAITED;
        }
        if (atLimit && node.outbox().moves(entityId, version, node.maps())) {
            return Verdict.AT_LIMIT;
        }
        return Verdict.RUN;
    }

    /** Whether the node's present run hosts the region. */
    public static boolean hosts(UUID region, NodeView node) {
        var placement = node.maps().placement();
        return region != null && placement.get(region).filter(e -> e.node().equals(node.self())).isPresent()
               && placement.hosting(region).orElseThrow().isOf(node.outbox().run());
    }

    private static boolean has(UUID region, NodeView node) {
        return node.regions().has(region, node.maps().placement().hosting(region).orElseThrow());
    }

    /**
     * Whether an entity this node created finds its identifier in the map under another creator, a tombstone included.
     * The node asks after each batch it applies, keeps the identifier in its rejected set and reports it; the
     * tombstone may be dropped later.
     */
    public static boolean identifierRepeats(String entityId, boolean createdHere, Digest self, OwnershipMaps maps) {
        return createdHere && maps.ownership().creator(entityId).map(c -> !c.equals(self)).orElse(false);
    }
}
