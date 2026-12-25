/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel.Publication;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link DistributedGhostManager} does over a {@link PublishingGhostChannel}: it publishes this rank's boundary,
 * and puts each rank's publication in place of that rank's ghosts whole or not at all.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GhostPublicationTest {

    private static final byte     LEVEL = 10;
    private static final Duration WAIT  = Duration.ofSeconds(30);

    private final Channel channel = new Channel();

    @Test
    void aLocalRebuildKeepsTheFetchedGhostsOfEveryRankAndClearsTheRest() {
        var manager = manager(1, 2);
        channel.answer(1, 1L, ghost(1, 11));
        channel.answer(2, 1L, ghost(2, 21), ghost(2, 22));
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());
        manager.getGhostLayer().addGhostElement(ghost(3, 31));

        manager.rebuildLocalGhostLayer();

        assertEquals(Set.of(11L), ghostsOf(manager, 1));
        assertEquals(Set.of(21L, 22L), ghostsOf(manager, 2));
        assertEquals(Set.of(), ghostsOf(manager, 3), "a ghost that no fetch installed goes with the rebuild");
        assertEquals(3, manager.getGhostLayer().getNumGhostElements());
    }

    @Test
    void ghostsThatARankNoLongerPublishesGoAtTheNextFetch() {
        var manager = manager(1);
        channel.answer(1, 1L, ghost(1, 11), ghost(1, 12));
        manager.synchronizeWithAllProcesses(WAIT);
        channel.answer(1, 2L, ghost(1, 12));

        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());

        assertEquals(Set.of(12L), ghostsOf(manager, 1));
        channel.answer(1, 3L);
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());
        assertEquals(Set.of(), ghostsOf(manager, 1), "an empty publication is a publication");
        assertEquals(0, manager.getGhostLayer().getNumGhostElements());
    }

    @Test
    void removingARankDropsExactlyItsGhostsAndForgetsItsVersion() {
        var manager = manager(1, 2);
        channel.answer(1, 10L, ghost(1, 11));
        channel.answer(2, 10L, ghost(2, 21));
        manager.synchronizeWithAllProcesses(WAIT);

        manager.removeKnownProcess(1);

        assertEquals(Set.of(), ghostsOf(manager, 1));
        assertEquals(Set.of(21L), ghostsOf(manager, 2));
        manager.addKnownProcess(1);
        channel.answer(1, 3L, ghost(1, 13));
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete(), "a rank added again is taken at any version");
        assertEquals(Set.of(13L), ghostsOf(manager, 1));
    }

    @Test
    void shutdownDropsTheFetchedGhostsAndWithdrawsThePublication() {
        var manager = manager(1, 2);
        channel.answer(1, 1L, ghost(1, 11));
        channel.answer(2, 1L, ghost(2, 21));
        manager.synchronizeWithAllProcesses(WAIT);
        var published = channel.published.size();

        manager.shutdown();
        manager.publish();

        assertTrue(channel.withdrawn);
        assertEquals(0, manager.getGhostLayer().getNumGhostElements());
        assertEquals(published, channel.published.size(), "nothing is published after shutdown");
    }

    @Test
    void aPublicationHoldingAnotherRanksGhostIsRefusedWhole() {
        var manager = manager(1);
        channel.answer(1, 1L, ghost(1, 11));
        manager.synchronizeWithAllProcesses(WAIT);
        channel.answer(1, 2L, ghost(1, 12), ghost(2, 22));

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed());
        assertEquals(Set.of(11L), ghostsOf(manager, 1));
        assertEquals(Set.of(), ghostsOf(manager, 2));
        assertTrue(manager.isSyncOwed());
    }

    @Test
    void anOlderPublicationIsRefusedAndTheOneHeldIsTakenAgain() {
        var manager = manager(1);
        channel.answer(1, 10L, ghost(1, 11));
        manager.synchronizeWithAllProcesses(WAIT);
        channel.answer(1, 9L, ghost(1, 9));

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed());
        assertEquals(Set.of(11L), ghostsOf(manager, 1));
        channel.answer(1, 10L, ghost(1, 11));
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());
    }

    @Test
    void aPublicationThatAnotherSynchronizationHasOvertakenIsDroppedWithoutAFailure() {
        var manager = manager(1);
        channel.answer(1, 8L, ghost(1, 8));
        manager.synchronizeWithAllProcesses(WAIT);
        // The answer to the outer fetch is version 9; before it is given, another synchronization takes version 10
        channel.replies.put(1, () -> {
            channel.answer(1, 10L, ghost(1, 10));
            assertTrue(manager.synchronizeWithProcess(1, WAIT).complete());
            return CompletableFuture.completedFuture(new Publication<>(9L, List.of(ghost(1, 9))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertTrue(outcome.complete(), outcome::toString);
        assertEquals(Set.of(10L), ghostsOf(manager, 1));
    }

    @Test
    void aRankThatFailsKeepsItsGhostsWhileTheOthersAreReplaced() {
        var manager = manager(1, 2);
        channel.answer(1, 1L, ghost(1, 11));
        channel.answer(2, 1L, ghost(2, 21));
        manager.synchronizeWithAllProcesses(WAIT);
        channel.replies.put(1, () -> CompletableFuture.failedFuture(new IllegalStateException("broke off")));
        channel.answer(2, 2L, ghost(2, 22));

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed());
        assertEquals(Set.of(11L), ghostsOf(manager, 1));
        assertEquals(Set.of(22L), ghostsOf(manager, 2));
    }

    @Test
    void aFetchNotAnsweredInTimeIsCancelledAndItsRankKeepsItsGhosts() {
        var manager = manager(1, 2);
        channel.answer(1, 1L, ghost(1, 11));
        channel.answer(2, 1L, ghost(2, 21));
        manager.synchronizeWithAllProcesses(WAIT);
        var silent = new CompletableFuture<Publication<MortonKey, LongEntityID, String>>();
        channel.replies.put(2, () -> silent);
        channel.answer(1, 2L, ghost(1, 12));

        var outcome = manager.synchronizeWithAllProcesses(Duration.ofMillis(50));

        assertEquals(List.of(2), outcome.timedOut());
        assertTrue(silent.isCancelled());
        assertEquals(Set.of(12L), ghostsOf(manager, 1));
        assertEquals(Set.of(21L), ghostsOf(manager, 2));
        assertTrue(manager.isSyncOwed());
    }

    @Test
    void thePublicationOfARankRemovedWhileItWasAskedIsDropped() {
        var manager = manager(1);
        channel.replies.put(1, () -> {
            manager.removeKnownProcess(1);
            return CompletableFuture.completedFuture(new Publication<>(1L, List.of(ghost(1, 11))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertTrue(outcome.complete(), outcome::toString);
        assertEquals(Set.of(), ghostsOf(manager, 1));
    }

    @Test
    void aSynchronizationPublishesWithNoRankToFetchFrom() {
        var manager = manager();

        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());

        assertEquals(1, channel.published.size());
    }

    @Test
    void aPublicationThatFailsLeavesTheSynchronizationOwed() {
        var manager = manager(1);
        channel.publishFailure = new IllegalStateException("cannot publish");

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertNotNull(outcome.error());
        assertTrue(outcome.error().contains("cannot publish"), outcome.error());
        assertTrue(manager.isSyncOwed());
    }

    @Test
    void aPublicationIsTheBoundaryBetweenTwoWritesOfTheIndex() throws Exception {
        var writer = new AtomicReference<Thread>();
        var writerStateInPublish = new AtomicReference<Thread.State>();
        var write = new AtomicReference<Runnable>();
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator()) {
            @Override
            public String getEntity(LongEntityID entityId) {
                var task = write.getAndSet(null);
                if (task != null) {
                    // A write starts with the boundary half read: it has to wait for the publication
                    var thread = Thread.ofPlatform().daemon().start(task);
                    writer.set(thread);
                    writerStateInPublish.set(parkedOrEnded(thread));
                }
                return super.getEntity(entityId);
            }
        };
        var positions = List.of(new Point3f(10_000, 10_000, 10_000), new Point3f(30_000, 10_000, 10_000),
                                new Point3f(50_000, 10_000, 10_000));
        positions.forEach(position -> octree.insert(position, LEVEL, "before"));
        octree.setGhostType(GhostType.FACES);
        octree.setupDistributedGhosts(channel, ContentSerializer.STRING_SERIALIZER, LongEntityID.class, 0, 0L);
        for (var key : octree.getSpatialKeys()) {
            for (var neighbor : octree.getNeighborDetector().findFaceNeighbors(key)) {
                octree.setElementOwner(neighbor, 1);
            }
        }
        write.set(() -> positions.forEach(position -> octree.insert(position, LEVEL, "during")));

        octree.publishDistributedGhosts();

        assertEquals(Thread.State.WAITING, writerStateInPublish.get(), "the write waits for the publication");
        assertEquals(List.of("before", "before", "before"), contents(channel.published.getLast()));
        assertTrue(writer.get().join(Duration.ofSeconds(30)));
        octree.publishDistributedGhosts();
        assertEquals(6, channel.published.getLast().size(), "the next publication has what was written");
    }

    private static Thread.State parkedOrEnded(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var state = thread.getState();
        while (state != Thread.State.WAITING && state != Thread.State.TERMINATED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
            state = thread.getState();
        }
        return state;
    }

    private static List<String> contents(List<GhostElement<MortonKey, LongEntityID, String>> ghosts) {
        return ghosts.stream().map(GhostElement::getContent).toList();
    }

    private DistributedGhostManager<MortonKey, LongEntityID, String> manager(int... ranks) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var detector = new GhostBoundaryDetector<>(octree, octree.getNeighborDetector(), GhostType.FACES,
                                                   GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager<>(octree, channel, detector);
        for (var rank : ranks) {
            manager.addKnownProcess(rank);
        }
        return manager;
    }

    private static GhostElement<MortonKey, LongEntityID, String> ghost(int owner, long id) {
        return new GhostElement<>(new MortonKey(id, LEVEL), new LongEntityID(id), "ghost " + id,
                                  new Point3f(id, owner, 0), owner, 0L);
    }

    private static Set<Long> ghostsOf(DistributedGhostManager<MortonKey, LongEntityID, String> manager, int rank) {
        return manager.getGhostLayer()
                      .getAllGhostElements()
                      .stream()
                      .filter(ghost -> ghost.getOwnerRank() == rank)
                      .map(ghost -> ghost.getEntityId().getValue())
                      .collect(Collectors.toSet());
    }

    /** A publishing channel whose other ranks answer as a test says. */
    private static final class Channel implements PublishingGhostChannel<MortonKey, LongEntityID, String> {

        private final List<List<GhostElement<MortonKey, LongEntityID, String>>> published = new CopyOnWriteArrayList<>();
        private final Map<Integer, Supplier<CompletableFuture<Publication<MortonKey, LongEntityID, String>>>> replies =
        new ConcurrentHashMap<>();
        private volatile RuntimeException publishFailure;
        private volatile boolean          withdrawn;

        @SafeVarargs
        private void answer(int rank, long version, GhostElement<MortonKey, LongEntityID, String>... ghosts) {
            var publication = new Publication<>(version, new ArrayList<>(List.of(ghosts)));
            replies.put(rank, () -> CompletableFuture.completedFuture(publication));
        }

        @Override
        public void publish(List<GhostElement<MortonKey, LongEntityID, String>> boundary) {
            if (publishFailure != null) {
                throw publishFailure;
            }
            published.add(List.copyOf(boundary));
        }

        @Override
        public CompletableFuture<Publication<MortonKey, LongEntityID, String>> fetch(int targetRank) {
            return replies.get(targetRank).get();
        }

        @Override
        public void withdraw() {
            withdrawn = true;
        }

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> ghostElement) {
            throw new AssertionError("a publishing channel is not queued to");
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            throw new AssertionError("a publishing channel is not flushed");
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
}
