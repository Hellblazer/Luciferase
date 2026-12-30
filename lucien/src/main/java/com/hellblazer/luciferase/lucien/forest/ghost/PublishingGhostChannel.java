/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * A {@link GhostChannel} whose ranks publish and fetch: each rank publishes its own boundary elements where it is, and a
 * rank that wants another's ghosts fetches the whole of that rank's latest publication. No rank has to agree with
 * another about anything.
 *
 * <p>{@link DistributedGhostManager} uses {@link #publish} and {@link #fetch} on such a channel and never its
 * {@link #queueGhost} or {@link #flushToTarget}. Each synchronization publishes this rank's boundary and then replaces,
 * for each rank it asks, that rank's ghosts with the publication fetched, whole or not at all.
 *
 * @param <Key>     the type of spatial key
 * @param <ID>      the type of entity identifier
 * @param <Content> the type of content stored in entities
 * @author hal.hildebrand
 */
public interface PublishingGhostChannel<Key extends SpatialKey<Key>, ID extends EntityID, Content>
extends GhostChannel<Key, ID, Content> {

    /**
     * What a rank has published for a tree.
     *
     * @param version larger for each later publication of the same rank
     * @param ghosts  all of it
     */
    record Publication<Key extends SpatialKey<Key>, ID extends EntityID, Content>(long version,
                                                                                  List<GhostElement<Key, ID, Content>> ghosts) {
        public Publication {
            ghosts = List.copyOf(ghosts);
        }
    }

    /**
     * Make {@code boundary} what a fetch of this rank's tree is answered with, in place of any earlier publication. A
     * fetch already being answered gets the earlier one, whole. Local: it sends nothing.
     *
     * @param boundary this rank's boundary elements, possibly none
     */
    void publish(List<GhostElement<Key, ID, Content>> boundary);

    /**
     * Fetch what {@code targetRank} has published.
     *
     * @param targetRank the rank to ask
     * @return a future with the whole publication. It fails if the rank has published nothing, cannot be reached, or if
     *         any part of the reply cannot be taken. Cancelling it cancels the request
     */
    CompletableFuture<Publication<Key, ID, Content>> fetch(int targetRank);

    /** Stop answering fetches with a publication. */
    void withdraw();

    /**
     * Let go of whatever is kept in order to reach {@code rank}, so that a later fetch from it finds it afresh.
     * {@link DistributedGhostManager#removeKnownProcess} calls this: a rank removed and added again is reached where it
     * is then. Does nothing by default.
     *
     * @param rank the rank that was removed
     */
    default void forget(int rank) {
    }
}
