/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The entities that a node of a cluster has created, or got with a region before they ever moved, and that have not
 * left the world, and the way such a node creates one (RDR-025, "Entity identifiers").
 * <p>
 * No method takes an identifier for a new entity ({@link #came} takes those of entities that another node made, and those
 * of a saved world), and
 * outside this package no minter can be chosen: the public constructors mint random UUIDs of version 7, and the clock that one of them takes sets only their time field. So
 * through this class a caller cannot make an identifier again, not even by building a new object, as a restarted node
 * does.
 * <p>
 * {@link SubmitRule} takes a {@link #snapshot()}, which nothing else can make. Not thread-safe: the thread that decides
 * owns it.
 */
public final class CreatedEntities {

    /** The identifiers held at one moment. Immutable, and made by {@link #snapshot()} only. */
    public static final class Snapshot {

        private final Set<String> ids;

        private Snapshot(Set<String> ids) {
            this.ids = Collections.unmodifiableSet(new TreeSet<>(ids));
        }

        public boolean contains(String entityId) {
            return ids.contains(entityId);
        }

        /** In order; cannot be changed. */
        public Set<String> ids() {
            return ids;
        }
    }

    private final EntityIdMinter  minter;
    private final TreeSet<String> ids = new TreeSet<>();

    /** Mints random UUIDs of version 7, with the time of the system clock. */
    public CreatedEntities() {
        this(Clock.system());
    }

    /**
     * @param clock gives the time field of the identifiers; that they differ does not rest on it. {@link #create}
     * throws {@link IllegalStateException} while it reads below 0 or from 2^48 on
     */
    public CreatedEntities(Clock clock) {
        this(new RandomEntityIdMinter(clock));
    }

    /** For this package and its tests, which seed the minter. */
    CreatedEntities(EntityIdMinter minter) {
        this.minter = Objects.requireNonNull(minter, "minter");
    }

    /** An independent copy of the identifiers, minting from {@code minter} from here on. */
    CreatedEntities copy(EntityIdMinter minter) {
        var copy = new CreatedEntities(minter);
        copy.ids.addAll(ids);
        return copy;
    }

    /**
     * @param maps the node's maps, for the refusal: a copy, or the maps themselves read under the lock that blocks are
     *             applied under, since {@link OwnershipMaps} is not thread-safe
     * @return the identifier of a new entity of this node
     * @throws IllegalStateException    the minter gave an identifier that the ownership map holds, a tombstone
     *                                  included, or that this node has for another of its entities; or the clock reads
     *                                  no version 7 time. Nothing is created
     * @throws IllegalArgumentException the minter gave an identifier that cannot go on the log
     */
    public String create(OwnershipMaps maps) {
        var id = EntityIdentifiers.requireFits(EntityIds.require(minter.mint()));
        if (maps.ownership().creator(id).isPresent()) {
            throw new IllegalStateException("the minter gave an identifier that the ownership map holds: " + id);
        }
        if (!ids.add(id)) {
            throw new IllegalStateException("the minter gave the identifier of another entity created here: " + id);
        }
        return id;
    }

    /**
     * The entities of a region that this node takes up ({@link RegionStates#takeUp}) and that never moved: no map knows
     * them, so from here on this node accounts for them as for its own.
     */
    public void came(RegionState region) {
        region.entities().stream().filter(e -> e.version() == 0).forEach(e -> ids.add(e.entityId()));
    }

    /** An entity went with its region to another host, which accounts for it from here on if it never moved. */
    public void went(String entityId) {
        ids.remove(entityId);
    }

    /** The node's run is over: what it had of entities that never moved is in its backups. */
    public void clear() {
        ids.clear();
    }

    /**
     * An entity created here has left the world for good: it never moved and the caller has deleted it, or a removal of
     * it has taken effect. The node need not remember it any more.
     * <p>
     * Whether the caller's stores still hold it cannot be checked here. What the maps and the outbox show is: an entity
     * that the map has an owner for is still in the world, and one with a move or removal waiting for the log may be.
     *
     * @param maps   as in {@link #create}
     * @param outbox the node's
     * @return false, and nothing changes, for an identifier this object does not hold: one forgotten already, one of
     *         another node's, or one the node created before a restart
     * @throws IllegalStateException    the map gives the entity an owner; or a move or removal of it at the version the
     *                                  map has for it (0 where the map has no entry) waits for the log, in a batch that
     *                                  the map does not record as applied or held for the next one. One at another
     *                                  version does not stop it
     */
    public boolean forget(String entityId, OwnershipMaps maps, Outbox outbox) {
        if (!ids.contains(entityId)) {
            return false;
        }
        if (maps.ownership().owned(entityId).isPresent()) {
            throw new IllegalStateException("the entity is still in the world: " + entityId);
        }
        if (outbox.freezes(entityId, maps.ownership().version(entityId), maps)
            || outbox.moves(entityId, maps.ownership().version(entityId), maps)) {
            throw new IllegalStateException("a move or removal of the entity waits for the log: " + entityId);
        }
        ids.remove(entityId);
        return true;
    }

    /** Whether this node created the entity and has not forgotten it. */
    public boolean contains(String entityId) {
        return ids.contains(entityId);
    }

    /** The identifiers as they are now: what {@link SubmitRule.Inputs#created} takes. */
    public Snapshot snapshot() {
        return new Snapshot(ids);
    }
}
