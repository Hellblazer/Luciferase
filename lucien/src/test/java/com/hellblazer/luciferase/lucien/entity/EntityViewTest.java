/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/** A view of an entity is of a state between writes, however the entity is written. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class EntityViewTest {

    private static final Point3f FROM = new Point3f(100, 100, 100);
    private static final Point3f TO   = new Point3f(200, 200, 200);

    private final Octree<LongEntityID, String> octree = new Octree<>(new SequentialLongIDGenerator());
    private final LongEntityID                 id     = new LongEntityID(1);

    // The index writes a moved entity's position and then its bounds, under its write lock
    @Test
    void theIndexsViewWaitsOutAMoveBetweenItsTwoWrites() throws Exception {
        var between = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var bounds = new EntityBounds(new Point3f(90, 90, 90), new Point3f(110, 110, 110)) {
            @Override
            public EntityBounds movedWith(Point3f from, Point3f to) {
                between.countDown();
                await(proceed);
                return super.movedWith(from, to);
            }
        };
        octree.insert(id, FROM, (byte) 10, "content", bounds);

        var mover = start(() -> {
            octree.updateEntity(id, TO, (byte) 10);
            return null;
        });
        await(between);
        var reader = start(() -> octree.getEntityView(id).orElseThrow());
        awaitHeldUp(reader);
        proceed.countDown();

        assertMoved(reader.task.get(10, TimeUnit.SECONDS));
        mover.task.get(10, TimeUnit.SECONDS);
    }

    // A writer of the manager alone holds the entity's monitor over writes it makes as one
    @Test
    void theManagersViewWaitsOutAWriterThatHoldsTheEntitysMonitor() throws Exception {
        var manager = manager();
        var entity = manager.getEntity(id);
        var between = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);

        var writer = start(() -> {
            synchronized (entity) {
                entity.setPosition(TO);
                between.countDown();
                await(proceed);
                manager.setEntityBounds(id, around(TO));
            }
            return null;
        });
        await(between);
        var reader = start(() -> manager.getEntityView(id).orElseThrow());
        awaitHeldUp(reader);
        proceed.countDown();

        assertMoved(reader.task.get(10, TimeUnit.SECONDS));
        writer.task.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aWriteOfBoundsWaitsForTheEntitysMonitor() throws Exception {
        var manager = manager();
        var entity = manager.getEntity(id);
        Running<Object> writer;
        synchronized (entity) {
            writer = start(() -> {
                manager.setEntityBounds(id, around(TO));
                return null;
            });
            awaitHeldUp(writer);
            assertEquals(around(FROM).getMin(), entity.getBounds().getMin());
        }
        writer.task.get(10, TimeUnit.SECONDS);
        assertEquals(around(TO).getMin(), entity.getBounds().getMin());
    }

    @Test
    void aWriteOfAShapeWaitsForTheEntitysMonitor() throws Exception {
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        manager.createOrUpdateEntity(id, "content", FROM, null);
        var entity = manager.getEntity(id);
        Running<Object> writer;
        synchronized (entity) {
            writer = start(() -> {
                manager.setEntityCollisionShape(id, new SphereShape(FROM, 10));
                return null;
            });
            awaitHeldUp(writer);
            assertNull(entity.getBounds(), "the shape's box is not written yet");
        }
        writer.task.get(10, TimeUnit.SECONDS);
        assertEquals(around(FROM).getMin(), entity.getBounds().getMin());
    }

    private EntityManager<MortonKey, LongEntityID, String> manager() {
        var manager = new EntityManager<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        manager.createOrUpdateEntity(id, "content", FROM, around(FROM));
        return manager;
    }

    private static EntityBounds around(Point3f centre) {
        return new EntityBounds(centre, 10);
    }

    private static void assertMoved(EntityView<String> view) {
        assertEquals(TO, view.position());
        assertEquals(around(TO).getMin(), view.bounds().getMin(), "the position of one state, the bounds of another");
    }

    private record Running<T>(FutureTask<T> task, Thread thread) {
    }

    private interface Body<T> {
        T run() throws Exception;
    }

    private static <T> Running<T> start(Body<T> body) {
        var task = new FutureTask<T>(body::run);
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return new Running<>(task, thread);
    }

    /** Wait until the thread is parked or blocked on what another holds. It must not finish. */
    private static void awaitHeldUp(Running<?> running) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var state = running.thread.getState();
            if (state == Thread.State.TERMINATED) {
                fail("it did not wait for the writer");
            }
            if (state == Thread.State.BLOCKED || state == Thread.State.WAITING) {
                return;
            }
            Thread.onSpinWait();
        }
        fail("neither finished nor waiting");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("not released");
            }
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
