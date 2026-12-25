/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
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
 * <https://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostChannel;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An index with distributed ghosts and auto-sync, and a peer that does not answer: a local batch is taken out again once
 * the ghost sync has timed out, and the caller gets the failure. This records what two rules do together: a batch whose
 * ghost update fails is taken out (Luciferase-yzrg0), and a ghost sync that is not complete in time fails
 * (Luciferase-8znoq.73).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BatchGhostSyncTimeoutTest {

    private static final byte LEVEL = IndexKind.LEVEL;
    private static final int  BATCH = 8;

    enum Batch { PLAIN, SPANNING }

    /** A channel to one peer, whose flushes are never completed until it is told to answer. */
    private static final class Peer implements GhostChannel<MortonKey, LongEntityID, String> {
        private final List<CompletableFuture<Void>> flushes = new CopyOnWriteArrayList<>();
        private volatile boolean                    answers;

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            var flush = answers ? CompletableFuture.<Void>completedFuture(null) : new CompletableFuture<Void>();
            flushes.add(flush);
            return flush;
        }

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
        }

        @Override
        public int getTotalPendingCount() {
            return 0;
        }

        @Override
        public void clear() {
        }

        @Override
        public int getCurrentRank() {
            return 0;
        }

        @Override
        public long getTreeId() {
            return 0L;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }

    @ParameterizedTest
    @EnumSource(Batch.class)
    void aBatchIsTakenOutWhenAPeerDoesNotAnswerTheGhostSync(Batch batch) throws ReflectiveOperationException {
        var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var held = index.insert(new Point3f(9, 9, 9), LEVEL, "held");
        var peer = new Peer();
        index.setGhostType(GhostType.FACES);
        index.setupDistributedGhosts(peer, null, null, 0, 0L);
        index.addDistributedProcess(1);
        var ghosts = distributedGhosts(index);
        ghosts.setSyncTimeout(Duration.ofMillis(200));

        var thrown = assertThrows(CompletionException.class, () -> store(index, batch));

        assertInstanceOf(TimeoutException.class, thrown.getCause(), thrown.getMessage());
        assertEquals(1, peer.flushes.size(), "the peer was asked once");
        assertTrue(peer.flushes.getFirst().isCancelled(), "and its flush given up");
        assertEquals(0, thrown.getSuppressed().length, "the batch is not reported as one that stands");
        assertEquals(1, index.entityCount(), "nothing of the batch is left");
        assertEquals(new Point3f(9, 9, 9), index.getEntityPosition(held));
        IndexKind.assertFiled(index); // no node holds an entity of the batch
        assertTrue(ghosts.isSyncOwed(), "the peer is still owed a synchronization");

        // The same batch is kept once the peer answers: only the unanswered sync took it out
        peer.answers = true;
        store(index, batch);
        assertEquals(1 + BATCH, index.entityCount());
        IndexKind.assertFiled(index);
    }

    private static void store(Octree<LongEntityID, String> index, Batch batch) {
        var positions = IntStream.range(0, BATCH).mapToObj(i -> new Point3f(100 + 3_000 * i, 100, 100)).toList();
        var contents = positions.stream().map(p -> "c").toList();
        switch (batch) {
            case PLAIN -> index.insertBatch(positions, contents, LEVEL);
            case SPANNING -> index.insertBatchWithSpanning(positions.stream()
                                                                    .map(p -> new EntityBounds(p, 5f))
                                                                    .toList(), contents, LEVEL);
        }
    }

    /** The index offers no way to its distributed ghost manager, whose default sync timeout is 30 seconds. */
    @SuppressWarnings("unchecked")
    private static DistributedGhostManager<MortonKey, LongEntityID, String> distributedGhosts(
    Octree<LongEntityID, String> index) throws ReflectiveOperationException {
        AbstractSpatialIndex<MortonKey, LongEntityID, String> base = index;
        var field = base.ghost.getClass().getDeclaredField("distributedGhostManager");
        field.setAccessible(true);
        return (DistributedGhostManager<MortonKey, LongEntityID, String>) field.get(base.ghost);
    }
}
