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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every part an index builds, at construction and on reconfiguration, is handed the index's clock
 * (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class ClockPassDownTest {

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

    /** An octree whose batch insert takes five seconds of {@code clock}. */
    private static Octree<LongEntityID, String> slowBatches(TestClock clock) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator()) {
            @Override
            public List<LongEntityID> insertBatch(List<Point3f> positions, List<String> contents, byte level) {
                clock.advance(5_000);
                return super.insertBatch(positions, contents, level);
            }
        };
        octree.setClock(clock);
        return octree;
    }

    private static Octree<LongEntityID, String> octree() {
        return new Octree<>(new SequentialLongIDGenerator());
    }

    /** The age of a node lock is read on the strategy's clock: two seconds there make this one stale. */
    private static void assertLockAgesOn(Octree<LongEntityID, String> index, TestClock clock) {
        var locking = index.core.lockingStrategy();
        locking.executeWrite(1L, () -> null);
        clock.advance(2_000);

        locking.cleanupUnusedLocks(1_000);

        assertEquals(0, locking.getLockingStatistics().get("totalNodeLocks"));
    }

    @Test
    void theSubdivisionManagerTimesOnTheIndexClock() {
        var clock = new TestClock(1_000);
        var octree = octree();
        octree.setClock(clock);
        var node = new SpatialNodeImpl<LongEntityID>();
        node.addEntity(new LongEntityID(1));
        octree.subdivisionManager.deferSubdivision(new MortonKey(1), node, 1_000, (byte) 5);

        var result = octree.subdivisionManager.processAll(
        new DeferredSubdivisionManager.SubdivisionProcessor<MortonKey, LongEntityID, SpatialNodeImpl<LongEntityID>>() {
            @Override
            public Result subdivideNode(MortonKey nodeIndex, SpatialNodeImpl<LongEntityID> n, byte level) {
                clock.advance(3);
                return new Result(true, 8, 1);
            }
        });

        assertEquals(1, result.nodesProcessed);
        assertEquals(3_000_000L, result.processingTimeNanos);
    }

    @Test
    void parallelBulkOperationsTimeOnTheIndexClock() throws Exception {
        var clock = new TestClock(1_000);
        var octree = slowBatches(clock);

        var result = octree.insertBatchParallel(List.of(new Point3f(10, 10, 10)), List.of("a"), (byte) 10);

        assertEquals(Map.of("singleThreadedBatch", 5_000L, "total", 5_000L), result.getTimings());
    }

    @Test
    void reconfiguredParallelBulkOperationsTimeOnTheIndexClock() throws Exception {
        var clock = new TestClock(1_000);
        var octree = slowBatches(clock);
        octree.configureParallelOperations(ParallelBulkOperations.defaultConfig());

        var result = octree.insertBatchParallel(List.of(new Point3f(10, 10, 10)), List.of("a"), (byte) 10);

        assertEquals(Map.of("singleThreadedBatch", 5_000L, "total", 5_000L), result.getTimings());
    }

    @Test
    void theLockingStrategyAgesLocksOnTheIndexClock() {
        var clock = new TestClock(1_000);
        var octree = octree();
        octree.setClock(clock);

        assertLockAgesOn(octree, clock);
    }

    @Test
    void theReconfiguredLockingStrategyAgesLocksOnTheIndexClock() {
        var clock = new TestClock(1_000);
        var octree = octree();
        octree.setClock(clock);
        octree.configureFineGrainedLocking(FineGrainedLockingStrategy.defaultConfig());

        assertLockAgesOn(octree, clock);
    }

    @Test
    void theReconfiguredTreeBuilderTimesOnTheIndexClock() {
        var octree = octree();
        octree.setClock(new SteppingClock());
        octree.configureTreeBuilder(StackBasedTreeBuilder.defaultConfig());

        var result = octree.buildTreeStackBased(List.of(new Point3f(10, 10, 10), new Point3f(500, 500, 500)),
                                                List.of("a", "b"), (byte) 10);

        var step = SteppingClock.STEP;
        assertEquals(Map.of("preparation", step, "construction", step), result.phaseTimes);
        assertEquals(5 * step, result.timeTaken);
    }

    /** The bulk insert rate is only logged, so the log line is where the lifecycle manager's clock shows. */
    @Test
    void theEntityLifecycleTimesBulkInsertsOnTheIndexClock() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10_000, (byte) 10);
        octree.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(false));
        octree.setClock(new SteppingClock());
        var bounds = new ArrayList<EntityBounds>();
        var contents = new ArrayList<String>();
        for (int i = 0; i < 1_001; i++) {
            bounds.add(new EntityBounds(new Point3f(10, 10, 10), new Point3f(11, 11, 11)));
            contents.add("e" + i);
        }
        var logger = (Logger) LoggerFactory.getLogger(EntityLifecycleManager.class);
        var level = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);

        try {
            octree.insertBatchWithSpanning(bounds, contents, (byte) 5);
        } finally {
            logger.setLevel(level);
            logger.detachAppender(appender);
        }

        // one read before the batch and one after it: one step, 7 ms, whatever the machine does
        var expected = String.format("Bulk inserted 1001 entities with spanning in %.2fms (%.0f entities/sec)", 7.0,
                                     1_001 * 1_000.0 / 7);
        assertEquals(List.of(expected), appender.list.stream()
                                                     .map(ILoggingEvent::getFormattedMessage)
                                                     .filter(m -> m.startsWith("Bulk inserted"))
                                                     .toList());
    }
}
