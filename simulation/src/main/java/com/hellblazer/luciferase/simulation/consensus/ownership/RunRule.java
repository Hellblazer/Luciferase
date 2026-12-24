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
 */
public final class RunRule {

    public enum Verdict {
        RUN,
        /**
         * The node's run is not open: the batch that opens it is not applied yet, or a late opening has closed it. It
         * must not act on a half-replayed log, or on entities that the log no longer holds it to.
         */
        NOT_OPENED,
        /** The identifier repeats another node's, or this node has rejected it before. */
        REJECTED_IDENTIFIER,
        /** The map names another owner, or the entity is not in the map and this node did not create it. */
        OTHER_OWNER,
        /** The map holds a tombstone: the entity has no owner. */
        REMOVED,
        /** This node has the padding mark. */
        PADDING,
        /** A move or removal of the entity at its current version waits for the log. */
        UNDECIDED,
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
     * @param rejected identifiers this node has rejected
     */
    public record NodeView(boolean hasLog, Digest self, OwnershipMaps maps, Outbox outbox, Set<String> rejected) {
        public NodeView {
            Objects.requireNonNull(self, "self");
            Objects.requireNonNull(maps, "maps");
            Objects.requireNonNull(outbox, "outbox");
            Objects.requireNonNull(rejected, "rejected");
        }
    }

    private RunRule() {
    }

    /**
     * @param entityId    the entity
     * @param createdHere whether this node created it since it started
     * @param cell        the cell of the bubble that holds it; its own position does not count
     */
    public static Verdict mayRun(String entityId, boolean createdHere, TetreeKey<?> cell, NodeView node) {
        if (!node.hasLog()) {
            return Verdict.RUN;
        }
        if (!node.outbox().isOpen(node.self(), node.maps())) {
            return Verdict.NOT_OPENED;
        }
        return whenOpen(entityId, createdHere, cell, node);
    }

    /**
     * What {@link #mayRun} answers, in a world with a log, when the node's run is open. {@link SubmitRule} asks it for
     * a removal that was asked for while the node still ran the entity.
     */
    static Verdict whenOpen(String entityId, boolean createdHere, TetreeKey<?> cell, NodeView node) {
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
        if (node.outbox().freezes(entityId, ownership.version(entityId), node.maps())) {
            return Verdict.UNDECIDED;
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
