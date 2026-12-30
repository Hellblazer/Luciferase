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
import com.hellblazer.luciferase.lucien.balancing.BalanceConfiguration;
import com.hellblazer.luciferase.lucien.balancing.BalanceMetrics;
import com.hellblazer.luciferase.lucien.balancing.DefaultBalancingStrategy;
import com.hellblazer.luciferase.lucien.balancing.DefaultParallelBalancer;
import com.hellblazer.luciferase.lucien.balancing.LocalBalancePhase;
import com.hellblazer.luciferase.lucien.collision.CollisionSystem;
import com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import com.hellblazer.luciferase.lucien.occlusion.DSOCConfiguration;
import com.hellblazer.luciferase.lucien.occlusion.DsocController;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeBalancer;
import com.hellblazer.luciferase.lucien.profiler.SpatialIndexProfiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A clock that cannot time work ({@link Clock#fixed}) is refused where it is offered, before anything has changed, and
 * not from the middle of a later operation (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TimingClockRefusalTest {

    private static Octree<LongEntityID, String> octree(int maxEntitiesPerNode) {
        return new Octree<>(new SequentialLongIDGenerator(), maxEntitiesPerNode, (byte) 10);
    }

    private static DSOCConfiguration dsocEnabled() {
        return DSOCConfiguration.defaultConfig().withEnabled(true);
    }

    private static void insert(Octree<LongEntityID, String> index, int count) {
        for (int i = 0; i < count; i++) {
            index.insert(new Point3f(100 + i, 100, 100), (byte) 5, "e" + i);
        }
    }

    private static Object fieldOf(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    field.setAccessible(true);
                    return field.get(target);
                }
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void refused(Runnable offer) {
        assertThrows(IllegalArgumentException.class, offer::run);
    }

    @Test
    void anIndexInBulkLoadingModeRefusesAFixedClock() {
        var clock = new TestClock(1_000);
        var index = octree(2);
        index.setClock(clock);
        index.enableBulkLoading();

        refused(() -> index.setClock(Clock.fixed(5)));

        insert(index, 3); // the third one defers a subdivision, which is timed
        index.finalizeBulkLoading();
        assertEquals(3, index.entityCount());
        assertEquals(1_000, index.indexClock().currentTimeMillis(), "the previous clock is still in force");
    }

    @Test
    void anIndexWithDsocRefusesAFixedClockAndKeepsTheOldOneEverywhere() throws Exception {
        var clock = new TestClock(1_000);
        var index = octree(10);
        index.setClock(clock);
        index.enableDSOC(dsocEnabled(), 256, 256);
        var controller = fieldOf(index, "dsoc");

        refused(() -> index.setClock(Clock.fixed(5)));

        assertSame(clock, fieldOf(index, "clock"));
        assertSame(clock, fieldOf(controller, "clock"));
        assertSame(clock, fieldOf(fieldOf(fieldOf(controller, "frameManager"), "origin"), "clock"));
        assertSame(clock, fieldOf(fieldOf(controller, "occlusionCuller"), "clock"));
    }

    @Test
    void anAutoBalancingIndexRefusesAFixedClockAndInsertsGoOn() {
        var index = octree(2);
        index.setBalancingStrategy(new DefaultBalancingStrategy<>(0.25, 0.9, 0.3, 0, 2));
        index.setAutoBalancingEnabled(true);

        refused(() -> index.setClock(Clock.fixed(5)));

        insert(index, 40);
        assertEquals(40, index.entityCount());
    }

    @Test
    void anIndexRefusesItsOwnClock() throws Exception {
        var clock = new TestClock(1_000);
        var index = octree(10);
        index.setClock(clock);

        refused(() -> index.setClock(index.indexClock()));
        refused(() -> index.setClock(new DelegatingClock(index::indexClock)));

        assertSame(clock, fieldOf(index, "clock"));
        assertEquals(1_000, index.indexClock().currentTimeMillis());
    }

    @Test
    void everyTimedObjectRefusesAFixedClock() throws Exception {
        var fixed = Clock.fixed(5);
        var clock = new TestClock(1_000);
        var configuration = BalanceConfiguration.defaultConfig();

        refused(() -> new DeferredSubdivisionManager<MortonKey, LongEntityID>(fixed));
        refused(() -> new FrameManager(fixed));
        refused(() -> new SpatialIndexProfiler<>(octree(10), fixed));
        refused(() -> new DefaultParallelBalancer<MortonKey, LongEntityID, String>(configuration, null, fixed));
        refused(() -> new LocalBalancePhase<MortonKey, LongEntityID, String>(configuration, new BalanceMetrics(),
                                                                            fixed));

        var frames = new FrameManager(clock);
        refused(() -> frames.setClock(fixed));
        assertSame(clock, fieldOf(fieldOf(frames, "origin"), "clock"));

        var collisions = new CollisionSystem<LongEntityID, String>(octree(10));
        collisions.setClock(clock);
        refused(() -> collisions.setClock(fixed));
        assertSame(clock, fieldOf(collisions, "clock"));

        var balancer = new DefaultParallelBalancer<MortonKey, LongEntityID, String>(configuration, null, clock);
        refused(() -> balancer.setClock(fixed));
        assertSame(clock, fieldOf(balancer, "clock"));

        var phase = new LocalBalancePhase<MortonKey, LongEntityID, String>(configuration, new BalanceMetrics(), clock);
        refused(() -> phase.setClock(fixed));
        assertSame(clock, fieldOf(phase, "clock"));
    }

    /** With DSOC off a controller builds nothing that would refuse the clock for it. */
    @Test
    void aDsocControllerRefusesAFixedClockItself() {
        refused(() -> new DsocController<MortonKey, LongEntityID, String>(null, null, null,
                                                                         DSOCConfiguration.defaultConfig(), 256, 256,
                                                                         Clock.fixed(5)));
    }

    /** The controller's parts refuse such a clock too, but only after the controller would have stored it. */
    @Test
    void aDsocControllerKeepsItsClockWhenItRefusesOne() throws Exception {
        var clock = new TestClock(1_000);
        var index = octree(10);
        index.setClock(clock);
        index.enableDSOC(dsocEnabled(), 256, 256);
        var controller = (DsocController<?, ?, ?>) fieldOf(index, "dsoc");

        refused(() -> controller.setClock(Clock.fixed(5)));

        assertSame(clock, fieldOf(controller, "clock"));
    }

    @Test
    void theEntityLifecycleManagerRefusesAFixedClock() {
        refused(() -> new EntityLifecycleManager<MortonKey, LongEntityID, String>(null, null, null, Clock.fixed(5)));
    }

    @Test
    void anOctreeBalancerRefusesAFixedClockAndKeepsTheOldOne() throws Exception {
        var clock = new TestClock(1_000);
        var balancer = new OctreeBalancer<LongEntityID>(octree(10), null, (byte) 10, 10);
        balancer.setClock(clock);

        refused(() -> balancer.setClock(Clock.fixed(5)));

        assertSame(clock, fieldOf(balancer, "clock"));
    }

    /** A controller built from the old clock must not be published after the setter has found none to update. */
    @Test
    void aClockSetWhileDsocIsBeingEnabledReachesTheController() throws Exception {
        var building = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        var before = new TestClock(1_000) {
            @Override
            public long nanoTime() {
                if (armed.compareAndSet(true, false)) {
                    building.countDown();
                    await(release);
                }
                return super.nanoTime();
            }
        };
        var after = new TestClock(2_000);
        var index = octree(10);
        index.setClock(before);
        armed.set(true);

        var enable = new Thread(() -> index.enableDSOC(dsocEnabled(), 256, 256));
        enable.start();
        await(building);
        var replace = new Thread(() -> index.setClock(after));
        replace.start();
        awaitBlockedOrDone(replace);
        release.countDown();
        enable.join(10_000);
        replace.join(10_000);
        assertFalse(enable.isAlive(), "enableDSOC did not finish");
        assertFalse(replace.isAlive(), "setClock did not finish");

        assertSame(after, fieldOf(fieldOf(index, "dsoc"), "clock"));
        assertSame(after, fieldOf(index, "clock"));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** The other thread has either finished or is waiting for a monitor: it can go no further until we do. */
    private static void awaitBlockedOrDone(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, "the thread neither finished nor blocked");
            Thread.onSpinWait();
        }
    }
}
