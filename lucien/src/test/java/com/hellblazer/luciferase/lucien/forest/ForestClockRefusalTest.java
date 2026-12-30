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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.occlusion.DSOCConfiguration;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
 * A forest refuses a clock its trees cannot time work with before anything has changed, and a tree added while the clock
 * is being replaced ends up on the forest's clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestClockRefusalTest {

    private static Octree<LongEntityID, String> octree() {
        return new Octree<>(new SequentialLongIDGenerator());
    }

    private static Octree<LongEntityID, String> dsocOctree() {
        var octree = octree();
        octree.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true), 256, 256);
        return octree;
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

    @Test
    void aForestOfDsocTreesRefusesAFixedClockAndEveryTreeKeepsTheOldOne() throws Exception {
        var clock = new TestClock(1_000);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(clock);
        var first = dsocOctree();
        var second = dsocOctree();
        forest.addTree(first);
        forest.addTree(second);

        assertThrows(IllegalArgumentException.class, () -> forest.setClock(Clock.fixed(5)));

        assertSame(clock, fieldOf(forest, "clock"));
        for (var tree : new Octree<?, ?>[] { first, second }) {
            assertSame(clock, fieldOf(tree, "clock"));
            assertSame(clock, fieldOf(fieldOf(tree, "dsoc"), "clock"));
        }
    }

    @Test
    void aForestRefusesAFixedClockBeforeATreeIsAdded() throws Exception {
        var forest = new Forest<MortonKey, LongEntityID, String>();

        assertThrows(IllegalArgumentException.class, () -> forest.setClock(Clock.fixed(5)));
        assertThrows(IllegalArgumentException.class,
                     () -> new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), Clock.fixed(5)));
        var tree = dsocOctree();
        forest.addTree(tree);

        assertEquals(1, forest.getTreeCount());
        assertEquals(false, fieldOf(forest, "clockInjected"));
    }

    @Test
    void aForestRefusesItsOwnClock() throws Exception {
        var clock = new TestClock(1_000);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(clock);

        assertThrows(IllegalArgumentException.class, () -> forest.setClock(forest.clock()));

        assertSame(clock, fieldOf(forest, "clock"));
        assertEquals(1_000, forest.clock().currentTimeMillis());
    }

    /** The adding thread is held while it gives the new tree the old clock; the setter must not slip in between. */
    @Test
    void aTreeAddedWhileTheClockIsReplacedEndsOnTheNewClock() throws Exception {
        var adding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var armed = new AtomicBoolean();
        var tree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator()) {
            @Override
            public void setClock(Clock clock) {
                if (armed.compareAndSet(true, false)) {
                    adding.countDown();
                    await(release);
                }
                super.setClock(clock);
            }
        };
        var before = new TestClock(1_000);
        var after = new TestClock(2_000);
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(before);
        armed.set(true);

        var add = new Thread(() -> forest.addTree(tree));
        add.start();
        await(adding);
        var replace = new Thread(() -> forest.setClock(after));
        replace.start();
        awaitBlockedOrDone(replace);
        release.countDown();
        add.join(10_000);
        replace.join(10_000);
        assertFalse(add.isAlive(), "the add did not finish");
        assertFalse(replace.isAlive(), "setClock did not finish");

        assertSame(after, fieldOf(forest, "clock"));
        assertSame(after, fieldOf(tree, "clock"));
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
