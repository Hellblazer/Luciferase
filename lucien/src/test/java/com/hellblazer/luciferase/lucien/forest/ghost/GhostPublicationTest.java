/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.balancing.fault.GhostSyncCallback;
import com.hellblazer.luciferase.lucien.entity.EntityView;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel.Publication;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aPublicationWithAKeyThisLayerCannotHoldChangesNothing() {
        var manager = manager(1, 2);
        channel.answer(1, 1L, ghost(1, 11), ghost(1, 13));
        channel.answer(2, 1L, ghost(2, 21));
        manager.synchronizeWithAllProcesses(WAIT);
        // A key of a tetrahedral index among the Morton keys of this one
        var stray = (GhostElement<MortonKey, LongEntityID, String>) (GhostElement) new GhostElement(
        TetreeKey.getRoot(), new LongEntityID(14), "stray", new Point3f(1, 1, 1), 1, 0L);
        channel.answer(1, 2L, ghost(1, 12), stray);

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed(), outcome::toString);
        assertEquals(Set.of(11L, 13L), ghostsOf(manager, 1));
        assertEquals(Set.of(21L), ghostsOf(manager, 2));
        assertEquals(3, manager.getGhostLayer().getNumGhostElements());
    }

    private static Stream<Arguments> indexes() {
        var ids = new SequentialLongIDGenerator();
        return Stream.of(Arguments.of(new Octree<LongEntityID, String>(ids), TetreeKey.getRoot()),
                         Arguments.of(new SFCArrayIndex<LongEntityID, String>(ids), TetreeKey.getRoot()),
                         Arguments.of(new Tetree<LongEntityID, String>(ids), MortonKey.getRoot()),
                         Arguments.of(new Prism<LongEntityID, String>(ids), MortonKey.getRoot()),
                         Arguments.of(new PyramidIndex<LongEntityID, String>(ids), TetreeKey.getRoot()));
    }

    /** The ghost layer is empty, so it holds nothing that a foreign key could fail to be ordered with. */
    @ParameterizedTest
    @MethodSource("indexes")
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aPublicationOfKeysOfAnotherKindOfIndexIsRefused(AbstractSpatialIndex index, SpatialKey foreign) {
        var detector = new GhostBoundaryDetector(index, index.getNeighborDetector(), GhostType.FACES,
                                                 GhostAlgorithm.MINIMAL);
        var manager = new DistributedGhostManager(index, (PublishingGhostChannel) channel, detector);
        manager.addKnownProcess(1);
        channel.answer(1, 1L, (GhostElement) new GhostElement(foreign, new LongEntityID(1), "stray",
                                                              new Point3f(1, 1, 1), 1, 0L));

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed(), outcome::toString);
        assertEquals(0, manager.getGhostLayer().getNumGhostElements());
        channel.answer(1, 2L, (GhostElement) new GhostElement(index.rootKey(), new LongEntityID(2), "own",
                                                              new Point3f(1, 1, 1), 1, 0L));
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete(), "a key of the index's kind is taken");
        assertEquals(1, manager.getGhostLayer().getNumGhostElements());
    }

    @Test
    void aSynchronizationOfAShutDownManagerIsNotComplete() {
        var manager = manager(1);
        channel.answer(1, 1L, ghost(1, 11));
        manager.shutdown();

        for (var outcome : List.of(manager.synchronizeWithAllProcesses(WAIT), manager.synchronizeWithProcess(1, WAIT))) {
            assertFalse(outcome.complete(), outcome::toString);
            assertTrue(outcome.error().contains("is shut down"), outcome::toString);
        }
        assertThrows(CompletionException.class, manager::createDistributedGhostLayer);
        assertEquals(0, manager.getGhostLayer().getNumGhostElements());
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
    void thePublicationOfARankRemovedWhileItWasAskedIsDroppedAndNobodyIsReportedHealthy() {
        var manager = manager(1);
        var callback = callbackOf(manager);
        channel.replies.put(1, () -> {
            manager.removeKnownProcess(1);
            return CompletableFuture.completedFuture(new Publication<>(1L, List.of(ghost(1, 11))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed(), outcome::toString);
        assertEquals(Set.of(), ghostsOf(manager, 1));
        assertEquals(List.of(), callback, "a removed rank is told of as neither healthy nor failed");
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete(), "the next one has nothing to ask it");
        assertFalse(manager.isSyncOwed());
    }

    @Test
    void aRankRemovedAndAddedAgainWhileItWasAskedIsAFailureAndStaysOwed() {
        var manager = manager(1);
        var callback = callbackOf(manager);
        channel.replies.put(1, () -> {
            manager.removeKnownProcess(1);
            manager.addKnownProcess(1);
            return CompletableFuture.completedFuture(new Publication<>(1L, List.of(ghost(1, 11))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed(), outcome::toString);
        assertEquals(Set.of(), ghostsOf(manager, 1));
        assertTrue(manager.isSyncOwed());
        assertEquals(List.of("failure 1"), callback);
        channel.answer(1, 2L, ghost(1, 12));
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());
        assertEquals(Set.of(12L), ghostsOf(manager, 1));
    }

    @Test
    void aRankAddedAgainAndFetchedByAnotherSynchronizationIsASuccess() {
        var manager = manager(1);
        channel.replies.put(1, () -> {
            manager.removeKnownProcess(1);
            manager.addKnownProcess(1);
            channel.answer(1, 10L, ghost(1, 10));
            assertTrue(manager.synchronizeWithProcess(1, WAIT).complete());
            return CompletableFuture.completedFuture(new Publication<>(9L, List.of(ghost(1, 9))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertTrue(outcome.complete(), outcome::toString);
        assertEquals(Set.of(10L), ghostsOf(manager, 1));
    }

    @Test
    void aRankRemovedWhileAnotherIsAskedIsNotPutBack() {
        var manager = manager(1, 2);
        channel.answer(2, 1L, ghost(2, 21));
        channel.replies.put(1, () -> {
            manager.removeKnownProcess(2);
            return CompletableFuture.completedFuture(new Publication<>(1L, List.of(ghost(1, 11))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(2), outcome.failed(), outcome::toString);
        assertEquals(Set.of(11L), ghostsOf(manager, 1));
        assertEquals(Set.of(), ghostsOf(manager, 2));
    }

    @Test
    void aShutdownWhileARankIsAskedIsAFailureAndNobodyIsReportedHealthy() {
        var manager = manager(1);
        var callback = callbackOf(manager);
        channel.replies.put(1, () -> {
            manager.shutdown();
            return CompletableFuture.completedFuture(new Publication<>(1L, List.of(ghost(1, 11))));
        });

        var outcome = manager.synchronizeWithAllProcesses(WAIT);

        assertEquals(List.of(1), outcome.failed(), outcome::toString);
        assertEquals(0, manager.getGhostLayer().getNumGhostElements());
        assertEquals(List.of(), callback);
    }

    @Test
    void aSynchronizationWithNoRankToFetchFromCountsForTheSyncInterval() {
        var clock = new TestClock(100_000L);
        var manager = manager();
        manager.setClock(clock);

        manager.synchronizeIfDue();
        manager.synchronizeIfDue();

        assertEquals(1, channel.published.size(), "the second is not due: the index is not scanned again");
        clock.advance(30_001L);
        manager.synchronizeIfDue();
        assertEquals(2, channel.published.size());
    }

    @Test
    void aSynchronizationPublishesWithNoRankToFetchFrom() {
        var manager = manager();

        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());

        assertEquals(1, channel.published.size());
    }

    @Test
    void nothingIsPublishedBeforeAnOwnerIsRegistered() {
        var manager = managerWithoutOwners(1);
        channel.answer(1, 1L);

        manager.publish();
        assertTrue(manager.synchronizeWithAllProcesses(WAIT).complete());

        assertEquals(0, channel.published.size(), "an empty publication would be taken in place of a peer's ghosts");
        manager.setElementOwner(new MortonKey(0, LEVEL), 1);
        manager.publish();
        assertEquals(1, channel.published.size());
    }

    @Test
    void aSecondSetupDropsWhatTheFirstFetchedAndWithdrawsWhatItPublished() {
        var standing = new Point3f(10_000, 10_000, 10_000);
        var octree = boundaryOctree(List.of(standing));
        octree.insert(standing, LEVEL, "standing");
        octree.addDistributedProcess(1);
        channel.answer(1, 1L, ghost(1, 11));
        octree.synchronizeDistributedGhosts();
        assertEquals(1, octree.getGhostLayer().getNumGhostElements());
        var second = new Channel();

        octree.setupDistributedGhosts(second, ContentSerializer.STRING_SERIALIZER, LongEntityID.class, 0, 0L);

        assertTrue(channel.withdrawn);
        assertEquals(0, octree.getGhostLayer().getNumGhostElements(), "no fetch of the new manager installed it");
        second.answer(1, 1L, ghost(1, 12));
        octree.addDistributedProcess(1);
        octree.synchronizeDistributedGhosts();
        assertEquals(List.of("ghost 12"), contents(List.copyOf(octree.getGhostLayer().getAllGhostElements())));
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
            // The read a publication makes of each boundary entity
            @Override
            public Optional<EntityView<String>> getEntityView(LongEntityID entityId) {
                var task = write.getAndSet(null);
                if (task != null) {
                    // A write starts with the boundary half read: it has to wait for the publication
                    var thread = Thread.ofPlatform().daemon().start(task);
                    writer.set(thread);
                    writerStateInPublish.set(parkedOrEnded(thread));
                }
                return super.getEntityView(entityId);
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

        assertNotNull(writer.get(), "the publication read no entity through the hook, so nothing was written during it");
        assertEquals(Thread.State.WAITING, writerStateInPublish.get(), "the write waits for the publication");
        assertEquals(List.of("before", "before", "before"), contents(channel.published.getLast()));
        assertTrue(writer.get().join(Duration.ofSeconds(30)));
        octree.publishDistributedGhosts();
        assertEquals(6, channel.published.getLast().size(), "the next publication has what was written");
    }

    @ParameterizedTest(name = "deferred subdivision {0}")
    @ValueSource(booleans = { false, true })
    void aRefusedBatchIsPublishedAgainWithoutIt(boolean deferred) {
        // Deferred, the synchronization runs as part of storing the batch; otherwise after it, outside the write lock
        var standing = new Point3f(10_000, 10_000, 10_000);
        var batch = List.of(new Point3f(30_000, 10_000, 10_000), new Point3f(50_000, 10_000, 10_000));
        var octree = boundaryOctree(Stream.concat(Stream.of(standing), batch.stream()).toList());
        octree.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(deferred));
        octree.insert(standing, LEVEL, "standing");
        octree.addDistributedProcess(1);
        channel.replies.put(1, () -> CompletableFuture.failedFuture(new IllegalStateException("down")));

        assertThrows(CompletionException.class,
                     () -> octree.insertBatch(batch, List.of("batch", "batch"), LEVEL));

        assertEquals(1, octree.entityCount());
        assertTrue(channel.published.stream().anyMatch(published -> contents(published).contains("batch")),
                   "the batch had been published before the synchronization failed");
        assertEquals(List.of("standing"), contents(channel.published.getLast()));
    }

    /** An octree with distributed ghosts over {@link #channel}, in which entities at {@code positions} are boundary. */
    private Octree<LongEntityID, String> boundaryOctree(List<Point3f> positions) {
        var probe = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        positions.forEach(position -> probe.insert(position, LEVEL, "probe"));
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setGhostType(GhostType.FACES);
        octree.setupDistributedGhosts(channel, ContentSerializer.STRING_SERIALIZER, LongEntityID.class, 0, 0L);
        for (var key : probe.getSpatialKeys()) {
            for (var neighbor : probe.getNeighborDetector().findFaceNeighbors(key)) {
                octree.setElementOwner(neighbor, 1);
            }
        }
        return octree;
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

    /** What the manager's sync callback is told from here on. */
    private static List<String> callbackOf(DistributedGhostManager<MortonKey, LongEntityID, String> manager) {
        var told = new CopyOnWriteArrayList<String>();
        manager.registerSyncCallback(new GhostSyncCallback() {
            @Override
            public void onSyncSuccess(int rank) {
                told.add("success " + rank);
            }

            @Override
            public void onSyncFailure(int rank, Exception cause) {
                told.add("failure " + rank);
            }
        });
        return told;
    }

    private static List<String> contents(List<GhostElement<MortonKey, LongEntityID, String>> ghosts) {
        return ghosts.stream().map(GhostElement::getContent).toList();
    }

    /** A manager of rank 0 with {@code ranks} to fetch from, and one cell of rank 1's so that it publishes. */
    private DistributedGhostManager<MortonKey, LongEntityID, String> manager(int... ranks) {
        var manager = managerWithoutOwners(ranks);
        manager.setElementOwner(new MortonKey(0, LEVEL), 1);
        return manager;
    }

    private DistributedGhostManager<MortonKey, LongEntityID, String> managerWithoutOwners(int... ranks) {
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
