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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.profiler.SpatialIndexProfiler;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The index and the parts it builds read time through the clock the index was given (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class SpatialIndexClockInjectionTest {

    /** Moves on by {@link #STEP} milliseconds after every read, so a duration counts the reads inside it. */
    private static final class SteppingClock extends TestClock {
        static final long STEP = 7;

        SteppingClock() {
            super(1_000);
        }

        @Override
        public long currentTimeMillis() {
            var now = super.currentTimeMillis();
            advance(STEP);
            return now;
        }

        @Override
        public long nanoTime() {
            var now = super.nanoTime();
            advance(STEP);
            return now;
        }
    }

    @Test
    void entityDynamicsSampleOnTheIndexClock() {
        var clock = new TestClock(50_000);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(clock);
        octree.getEntityManager().setAutoDynamicsEnabled(true);
        var id = octree.insert(new Point3f(100, 100, 100), (byte) 10, "mover");
        octree.getEntityManager().getOrCreateDynamics(id).updatePosition(new Point3f(100, 100, 100), 50_000);

        clock.advance(2_000);
        octree.updateEntity(id, new Point3f(110, 100, 100), (byte) 10);

        // 10 units in exactly 2 seconds of the injected clock
        assertEquals(new Vector3f(5, 0, 0), octree.getEntityManager().getDynamics(id).getVelocity());
    }

    @Test
    void octreeBalancerTimesARebalanceOnTheIndexClock() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(new SteppingClock());

        // one read at the start, one at the end
        assertEquals(SteppingClock.STEP * 1_000_000, octree.rebalanceTree().timeTaken());
    }

    @Test
    void defaultBalancerTimesARebalanceOnTheIndexClock() {
        var pyramid = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        pyramid.setClock(new SteppingClock());

        // one read at the start, one at the end; nanoseconds, as the octree's balancer reports
        assertEquals(SteppingClock.STEP * 1_000_000, pyramid.rebalanceTree().timeTaken());
    }

    @Test
    void stackBasedBuildTimesComeFromTheIndexClock() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(new SteppingClock());

        var result = octree.buildTreeStackBased(List.of(new Point3f(10, 10, 10), new Point3f(500, 500, 500)),
                                                List.of("a", "b"), (byte) 10);

        var step = SteppingClock.STEP;
        assertEquals(Map.of("preparation", step, "construction", step), result.phaseTimes);
        assertEquals(5 * step, result.timeTaken);
    }

    @Test
    void deferredSubdivisionDurationComesFromItsClock() {
        var clock = new TestClock(1_000);
        var manager = new DeferredSubdivisionManager<MortonKey, LongEntityID>(100, true, 0.0, clock);
        var node = new SpatialNodeImpl<LongEntityID>();
        node.addEntity(new LongEntityID(1));
        manager.deferSubdivision(new MortonKey(1), node, 1, (byte) 5);

        var result = manager.processAll(
        new DeferredSubdivisionManager.SubdivisionProcessor<MortonKey, LongEntityID, SpatialNodeImpl<LongEntityID>>() {
            @Override
            public DeferredSubdivisionManager.SubdivisionProcessor.Result subdivideNode(MortonKey nodeIndex,
                                                                                        SpatialNodeImpl<LongEntityID> n,
                                                                                        byte level) {
                clock.advance(3);
                return new DeferredSubdivisionManager.SubdivisionProcessor.Result(true, 8, 1);
            }
        });

        assertEquals(1, result.nodesProcessed);
        assertEquals(3_000_000L, result.processingTimeNanos);
    }

    @Test
    void nodeLockCleanupAgesAgainstItsClock() {
        var clock = new TestClock(1_000);
        var locking = locking(clock);
        locking.executeWrite(1L, () -> null);
        clock.advance(500);
        locking.executeRead(2L, () -> null);
        clock.advance(600); // ages: node 1, 1100 ms; node 2, 600 ms

        locking.cleanupUnusedLocks(1_000);

        assertEquals(1, locking.getLockingStatistics().get("totalNodeLocks"));
    }

    @Test
    void nodeLockCleanupKeepsALockThatIsHeld() {
        var clock = new TestClock(1_000);
        var locking = locking(clock);
        var held = locking.acquireWriteLock(3L);
        clock.advance(10_000);

        locking.cleanupUnusedLocks(1_000);
        assertEquals(1, locking.getLockingStatistics().get("totalNodeLocks"));

        locking.releaseLock(3L, held.getStamp(), held.isOptimistic(), true);
        locking.cleanupUnusedLocks(1_000);
        assertEquals(0, locking.getLockingStatistics().get("totalNodeLocks"));
    }

    private static FineGrainedLockingStrategy<LongEntityID, String> locking(TestClock clock) {
        return new FineGrainedLockingStrategy<>(new Octree<>(new SequentialLongIDGenerator()),
                                                FineGrainedLockingStrategy.defaultConfig(), clock);
    }

    @Test
    void subdivisionCandidateIsStampedByTheClockItIsGiven() {
        var clock = new TestClock(1_000);

        var candidate = new DeferredSubdivisionManager.SubdivisionCandidate<>(
        new MortonKey(1), new SpatialNodeImpl<LongEntityID>(), 1, (byte) 5, clock);

        assertEquals(1_000_000_000L, candidate.timestamp);
    }

    @Test
    void subdivisionCandidateGivenNoClockIsStampedByTheSystemClock() {
        var system = Clock.system();

        var before = system.nanoTime();
        var candidate = new DeferredSubdivisionManager.SubdivisionCandidate<>(
        new MortonKey(1), new SpatialNodeImpl<LongEntityID>(), 1, (byte) 5);
        var after = system.nanoTime();

        assertTrue(candidate.timestamp - before >= 0 && after - candidate.timestamp >= 0,
                   () -> before + " <= " + candidate.timestamp + " <= " + after);
    }

    @Test
    void profilerDurationsComeFromItsClock() {
        var clock = new TestClock(1_000);
        var profiler = new SpatialIndexProfiler<>(
        new Octree<LongEntityID, String>(new SequentialLongIDGenerator()), clock);

        profiler.profile(SpatialIndexProfiler.OperationType.INSERT, () -> {
            clock.advance(4);
            return null;
        });

        var report = profiler.generateReport().operationReports.get(SpatialIndexProfiler.OperationType.INSERT);
        assertEquals(4.0, report.totalTimeMillis, 0.0);
        assertEquals(4.0, report.maxTimeMillis, 0.0);
    }
}
