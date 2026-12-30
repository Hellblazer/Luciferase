/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link AdaptiveForest#whenAdaptationQuiescent}: pending while an adaptation is queued or running, complete otherwise.
 * The tests hold the adaptation thread inside an event listener, so each state is reached and not waited for.
 *
 * @author hal.hildebrand
 */
class AdaptiveForestQuiescenceTest {

    private final SequentialLongIDGenerator idGenerator = new SequentialLongIDGenerator();
    /** One permit each time a subdivision is held. */
    private final Semaphore held    = new Semaphore(0);
    /** One permit lets one held subdivision go on. */
    private final Semaphore release = new Semaphore(0);
    /** Set when a held subdivision gave up waiting: the test then did not have the subdivision it thought it held. */
    private final AtomicBoolean holdExpired = new AtomicBoolean();

    private AdaptiveForest<MortonKey, LongEntityID, String> forest;

    @AfterEach
    void tearDown() {
        release.release(1_000);
        if (forest != null) {
            forest.shutdown();
        }
        assertFalse(holdExpired.get(), "a held subdivision was never released");
    }

    private AdaptiveForest<MortonKey, LongEntityID, String> forest(boolean autoSubdivision) {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(5)
                                                    .enableAutoSubdivision(autoSubdivision)
                                                    .enableAutoMerging(false)
                                                    .build();
        forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), config, idGenerator);
        return forest;
    }

    /** Add a tree holding ten entities, over the threshold of 7.5, all in its first octant. */
    private String addCrowdedTree(Octree<LongEntityID, String> index) {
        var treeId = forest.addTree(index);
        for (int i = 0; i < 10; i++) {
            var id = idGenerator.generateID();
            var position = new Point3f(1.0f + i, 1.0f + i, 1.0f + i);
            index.insert(id, position, (byte) 0, "e" + i);
            forest.trackEntityInsertion(treeId, id, position);
        }
        return treeId;
    }

    private String addCrowdedTree() {
        return addCrowdedTree(new Octree<>(idGenerator));
    }

    private void holdEverySubdivision() {
        forest.addEventListener(event -> {
            if (event instanceof ForestEvent.TreeSubdivided) {
                held.release();
                try {
                    if (!release.tryAcquire(60, TimeUnit.SECONDS)) {
                        holdExpired.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
    }

    private void awaitHeldSubdivision() throws InterruptedException {
        assertTrue(held.tryAcquire(60, TimeUnit.SECONDS), "a subdivision should have started");
    }

    @Test
    void aForestThatWasAskedForNothingIsQuiescent() {
        forest(false);
        addCrowdedTree();

        assertTrue(forest.whenAdaptationQuiescent().isDone());
    }

    @Test
    void theFutureCompletesOnlyWhenEveryQueuedSubdivisionHasFinished() throws Exception {
        forest(false);
        addCrowdedTree();
        addCrowdedTree();
        holdEverySubdivision();

        forest.checkAndAdapt();
        awaitHeldSubdivision();
        var waiter = forest.whenAdaptationQuiescent();
        var givenUp = forest.whenAdaptationQuiescent();
        assertFalse(waiter.isDone(), "one subdivision is running and one is queued");
        givenUp.cancel(false);
        assertFalse(waiter.isDone(), "one caller's cancellation is not another's");

        release.release();
        awaitHeldSubdivision();
        assertFalse(waiter.isDone(), "the second subdivision is still running");

        release.release();
        waiter.get(60, TimeUnit.SECONDS);
        assertEquals(18, forest.getTreeCount(), "two parents and eight octants each");

        // A later round of work gets a future of its own
        forest.checkAndAdapt();
        awaitHeldSubdivision();
        var later = forest.whenAdaptationQuiescent();
        assertFalse(later.isDone(), "a crowded child is being split");
        release.release(2);
        later.get(60, TimeUnit.SECONDS);
        assertEquals(34, forest.getTreeCount(), "eight octants more under each of the two crowded children");
    }

    @Test
    void theFutureWaitsForThePeriodicAnalysis() throws Exception {
        forest(true);
        addCrowdedTree();
        holdEverySubdivision();

        // The forest runs this every ten seconds on its adaptation thread; here a thread of the test runs it
        var analysis = new Thread(forest::performDensityAnalysis);
        analysis.start();
        awaitHeldSubdivision();
        var waiter = forest.whenAdaptationQuiescent();
        assertFalse(waiter.isDone(), "the analysis is splitting a tree");

        release.release();
        waiter.get(60, TimeUnit.SECONDS);
        analysis.join();
        assertEquals(9, forest.getTreeCount());
    }

    @Test
    void anAdaptationThatThrowsStillReachesQuiescence() {
        forest(false);
        var index = new SFCArrayIndex<LongEntityID, String>(idGenerator);
        var treeId = forest.addTree(index);
        for (int i = 0; i < 10; i++) {
            var id = idGenerator.generateID();
            var position = new Point3f(1.0f + i, 1.0f + i, 1.0f + i);
            index.insert(id, position, (byte) 10, "e" + i);
            forest.trackEntityInsertion(treeId, id, position);
        }

        // The split reads the clock while it describes its first child, so it throws before it has made one
        forest.setClock(() -> {
            throw new IllegalStateException("clock failed");
        });

        forest.checkAndAdapt();
        awaitAdaptation(forest);

        assertEquals(1, forest.getTreeCount(), "the split failed, so no child was added");
        assertEquals(0, forest.getSubdivisionCount());
    }

    @Test
    void aShutdownThatDiscardsQueuedSubdivisionsStillReachesQuiescence() throws Exception {
        forest(false);
        addCrowdedTree();
        addCrowdedTree();
        holdEverySubdivision();

        forest.checkAndAdapt();
        awaitHeldSubdivision();
        var waiter = forest.whenAdaptationQuiescent();

        // An interrupted caller does not wait for the queue: the second subdivision is discarded
        Thread.currentThread().interrupt();
        forest.shutdown();
        assertTrue(Thread.interrupted(), "shutdown keeps the caller's interrupt");

        waiter.get(60, TimeUnit.SECONDS);
        assertEquals(10, forest.getTreeCount(), "one tree was split, and the other never was");
    }

    @Test
    void aCheckRefusedAfterShutdownLeavesNothingPending() {
        forest(false);
        addCrowdedTree();
        forest.shutdown();

        assertThrows(RejectedExecutionException.class, forest::checkAndAdapt);

        assertTrue(forest.whenAdaptationQuiescent().isDone());
    }
}
