/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.google.protobuf.Timestamp;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostBatch;

import java.util.List;
import java.util.OptionalLong;

/**
 * One publication of a rank's boundary in one tree: a ghost layer that is not changed once it is made, and its version.
 * A newer publication is another instance, so a reply being built from this one is this one whole.
 * <p>
 * The reply to a request for all of a publication carries the version in the batch's timestamp, to the millisecond,
 * and {@value #MARK} nanosecond beyond it. That nanosecond tells a publication from the reply of a server that has no
 * publication, whose timestamp is whole milliseconds or absent.
 *
 * @author hal.hildebrand
 */
final class PublishedGhostLayer<Key extends SpatialKey<Key>, ID extends EntityID, Content>
extends GhostLayer<Key, ID, Content> {

    private static final int MARK            = 1;
    private static final int NANOS_PER_MILLI = 1_000_000;

    private final long version;

    PublishedGhostLayer(GhostType ghostType, long version, List<GhostElement<Key, ID, Content>> boundary) {
        super(ghostType);
        this.version = version;
        boundary.forEach(this::addGhostElement);
    }

    /** The batch timestamp that says it is this publication, whole. */
    Timestamp stamp() {
        return Timestamp.newBuilder()
                        .setSeconds(Math.floorDiv(version, 1000L))
                        .setNanos((int) Math.floorMod(version, 1000L) * NANOS_PER_MILLI + MARK)
                        .build();
    }

    /** The version a batch says it is the publication of, or empty if it is not a publication. */
    static OptionalLong versionOf(GhostBatch batch) {
        var stamp = batch.getTimestamp();
        if (!batch.hasTimestamp() || stamp.getNanos() % NANOS_PER_MILLI != MARK) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(stamp.getSeconds() * 1000 + stamp.getNanos() / NANOS_PER_MILLI);
    }
}
