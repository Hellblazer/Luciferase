// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The box of the positions a manager holds, under concurrent writers and over a caller's storage (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PositionExtentTest {

    private static final int WRITERS = 3;
    private static final int ROUNDS  = 100_000;

    /** Two writers that extend different sides at once: neither side is lost. */
    @Test
    void concurrentWritersDoNotLoseEachOthersSides() throws InterruptedException {
        var extent = new PositionExtent[1];
        var arrived = new AtomicInteger();
        var round = new AtomicInteger();
        var lost = new AtomicInteger();
        var threads = new ArrayList<Thread>();
        extent[0] = new PositionExtent();
        for (var w = 0; w < WRITERS; w++) {
            var axis = w;
            threads.add(new Thread(() -> {
                for (var i = 0; i < ROUNDS; i++) {
                    meet(arrived, round, extent, lost);
                    var p = new Point3f(axis == 0 ? 1 : 0, axis == 1 ? 1 : 0, axis == 2 ? 1 : 0);
                    extent[0].writing(null, p);
                    extent[0].wrote();
                }
                meet(arrived, round, extent, lost);
            }));
        }

        threads.forEach(Thread::start);
        for (var thread : threads) {
            thread.join();
        }

        assertEquals(0, lost.get(), "rounds in which a side was lost");
    }

    /** The last writer to arrive checks the round just written and gives the next one an empty box. */
    private static void meet(AtomicInteger arrived, AtomicInteger round, PositionExtent[] extent,
                             AtomicInteger lost) {
        var mine = round.get();
        if (arrived.incrementAndGet() == WRITERS) {
            if (mine > 0) {
                var box = extent[0].bounds(Map.of());
                if (box.getMaxX() < 1 || box.getMaxY() < 1 || box.getMaxZ() < 1) {
                    lost.incrementAndGet();
                }
            }
            extent[0] = new PositionExtent();
            arrived.set(0);
            round.incrementAndGet();
        } else {
            var spins = 0;
            while (round.get() == mine) {
                if (++spins > 1_000) {
                    Thread.yield();
                } else {
                    Thread.onSpinWait();
                }
            }
        }
    }

    /** A position covered and not yet published stays covered, however often the box is asked for meanwhile. */
    @Test
    void workingTheBoxOutDoesNotDropAWriteUnderWay() {
        var extent = new PositionExtent();
        var entities = new ConcurrentHashMap<Integer, Entity<MortonKey, String>>();
        var near = new Point3f(1, 1, 1);
        var far = new Point3f(1_000, 1_000, 1_000);
        extent.writing(null, near);
        entities.put(0, new Entity<>("near", near));
        extent.wrote();

        extent.writing(null, far);
        extent.left(near);
        for (var i = 0; i < 5; i++) {
            assertEquals(1_000f, extent.bounds(entities).getMaxX(), "asked while the write is under way");
        }
        entities.put(1, new Entity<>("far", far));
        extent.wrote();

        assertEquals(1_000f, extent.bounds(entities).getMaxX());
    }

    /** An entity is out of the box once removed, though a listener told of its removal throws. */
    @Test
    void aRemovalWhoseListenerThrowsStillLeavesTheBox() {
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        manager.createOrUpdateEntity(new LongEntityID(0), "near", new Point3f(1, 1, 1), null);
        var far = new LongEntityID(1);
        manager.createOrUpdateEntity(far, "far", new Point3f(1_000, 1_000, 1_000), null);
        manager.addEntityLocation(far, new MortonKey(0L, (byte) 1));
        manager.addForgottenLocationListener((id, key) -> {
            throw new IllegalStateException("forced");
        });

        assertThrows(IllegalStateException.class, () -> manager.removeEntity(far));

        assertEquals(1f, manager.positionExtent().getMaxX());
    }

    /** A caller may write its storage map directly, so the box is all of space; direct writes are still recorded. */
    @Test
    void overACallersStorageTheBoxIsAllOfSpaceAndDirectWritesAreRecorded() {
        var ids = new SequentialLongIDGenerator();
        var manager = new EntityManager<MortonKey, LongEntityID, String>(ids, new ConcurrentHashMap<>());
        var id = ids.generateID();
        var entity = manager.createOrUpdateEntity(id, "e", new Point3f(1, 1, 1), null);
        var told = new ArrayList<LongEntityID>();
        manager.addChangeListener(told::add);

        entity.setPosition(new Point3f(500, 500, 500));

        assertTrue(manager.entitiesAwayFromNodes().contains(id), "recorded away from its nodes");
        assertTrue(told.contains(id), "the listeners are told");
        var box = manager.positionExtent();
        assertTrue(Float.isInfinite(box.getMaxX()) && Float.isInfinite(box.getMinX()), box.toString());
    }
}
