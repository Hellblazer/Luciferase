/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Objects;
import java.util.Set;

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
        /** The identifier repeats another node's, or this node has rejected it before. */
        REJECTED_IDENTIFIER,
        /** The map names another owner, or the entity is not in the map and this node did not create it. */
        OTHER_OWNER,
        /** The map holds a tombstone: the entity has no owner. */
        REMOVED,
        /** This node has the padding mark. */
        PADDING,
        /** The map waits for the entity's state, and this node, the owner, does not have it. */
        AWAITED,
        /**
         * The entity is to leave the world: a removal at its current version waits for the log, or its source removed it
         * while the move to this node was undecided.
         */
        REMOVING,
        /** A move of the entity waits for the log, and the entity stands as far outside its region as it may go. */
        AT_LIMIT,
        /** The placement map gives the entity's bubble to another node, or to none. */
        PLACED_ELSEWHERE
    }

    /**
     * What a node knows that does not differ from entity to entity.
     *
     * @param hasLog   whether the world has a log; a world without one transfers nothing
     * @param self     the node's member digest
     * @param maps     the two maps
     * @param outbox   the node's run and its undecided batches
     * @param states   the states it has received, and those it holds for sending
     * @param rejected identifiers this node has rejected
     * @param leased   whether the node holds its lease now, by the same maps ({@link Lease#held})
     */
    public record NodeView(boolean hasLog, Digest self, OwnershipMaps maps, Outbox outbox, HandoverStates states,
                           Set<String> rejected, boolean leased) {
        public NodeView {
            Objects.requireNonNull(self, "self");
            Objects.requireNonNull(maps, "maps");
            Objects.requireNonNull(outbox, "outbox");
            Objects.requireNonNull(states, "states");
            Objects.requireNonNull(rejected, "rejected");
        }
    }

    private RunRule() {
    }

    /**
     * @param entityId    the entity
     * @param createdHere whether this node created it since it started
     * @param cell        the cell of the bubble that holds it; its own position does not count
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
        var version = ownership.version(entityId);
        if (node.outbox().freezes(entityId, version, node.maps()) || node.states().removed(entityId)) {
            return Verdict.REMOVING;
        }
        if (entry != null && entry.awaited() != null && !node.states().arrived(entityId, entry.awaited())) {
            return Verdict.AWAITED;
        }
        if (atLimit && node.outbox().moves(entityId, version, node.maps())) {
            return Verdict.AT_LIMIT;
        }
        var placed = node.maps().placement().covering(cell);
        if (placed.isEmpty() || !placed.get().node().equals(node.self())) {
            return Verdict.PLACED_ELSEWHERE;
        }
        return Verdict.RUN;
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
