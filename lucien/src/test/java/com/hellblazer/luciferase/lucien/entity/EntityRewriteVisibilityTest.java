// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityManager#createOrUpdateEntity} rewrites an entity without the index lock and without moving it between
 * nodes, so the record that it is away from them has to hold through the whole rewrite (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class EntityRewriteVisibilityTest {

    private static final Point3f FILED = new Point3f(1_000, 1_000, 1_000);
    private static final Point3f MOVED = new Point3f(500_000, 500_000, 500_000);
    private static final byte    LEVEL = 12;

    private final Octree<LongEntityID, String> index = new Octree<>(new SequentialLongIDGenerator());

    private EntityManager<?, LongEntityID, String> manager() {
        return index.getEntityManager();
    }

    /** At every change the rewrite counts, a query around the new position finds the entity. */
    @Test
    void aRewriteThatMovesAnEntityNeverHidesIt() {
        var id = index.insert(FILED, LEVEL, "e");
        var found = new ArrayList<List<LongEntityID>>();
        manager().addChangeListener(changed -> found.add(index.kNearestNeighbors(MOVED, 1, 10f)));

        // the second rewrite starts from an entity that is already recorded as away
        manager().createOrUpdateEntity(id, "e", MOVED, null);
        manager().createOrUpdateEntity(id, "again", MOVED, null);

        assertFalse(found.isEmpty());
        for (int i = 0; i < found.size(); i++) {
            assertEquals(List.of(id), found.get(i), "query at change " + i);
        }
    }

    /**
     * An index move leaves the entity in no node between taking it out of the old ones and filing it in the new one. A
     * rewrite that starts there has moved the entity all the same, and the index files it at the move's target.
     */
    @Test
    void aRewriteStartedWhileAnIndexMoveHasTheEntityUnfiledIsFound() {
        var id = index.insert(FILED, LEVEL, "e");
        var target = new Point3f(900_000, 900_000, 900_000);
        var mover = Thread.currentThread();
        var rewrite = new Thread(() -> manager().createOrUpdateEntity(id, "rewritten", MOVED, null));
        manager().addChangeListener(changed -> {
            if (Thread.currentThread() == mover && rewrite.getState() == Thread.State.NEW
            && manager().getEntityLocations(changed).isEmpty()) {
                rewrite.start();
                try {
                    rewrite.join(TimeUnit.SECONDS.toMillis(30));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        });

        index.updateEntity(id, target, LEVEL);

        assertEquals(Thread.State.TERMINATED, rewrite.getState(), "the rewrite ran inside the move");
        assertEquals(MOVED, index.getEntityPosition(id));
        assertTrue(manager().entitiesAwayFromNodes().contains(id), "the entity is away from the nodes that hold it");
        assertEquals(List.of(id), index.kNearestNeighbors(MOVED, 1, 10f));
    }

    /**
     * The second of two rewrites to one position reads the position the first has written and finds nothing to record.
     * It must not then drop the record the first one makes.
     */
    @Test
    void twoRacingRewritesLeaveTheEntityRecorded() throws Exception {
        var id = index.insert(FILED, LEVEL, "e");
        var secondHasStarted = new CountDownLatch(1);
        var firstIsDone = new CountDownLatch(1);
        var second = new Thread(() -> manager().createOrUpdateEntity(id, "second", MOVED, null));
        var first = Thread.currentThread();

        // Called before the second rewrite reads the position, which it does when the first has written it
        manager().setEntityResetListener(entity -> {
            if (Thread.currentThread() == second) {
                secondHasStarted.countDown();
                await(firstIsDone);
            }
        });
        // Called when the first rewrite has written its position and not yet returned
        manager().addChangeListener(entity -> {
            if (Thread.currentThread() == first && second.getState() == Thread.State.NEW) {
                second.start();
                await(secondHasStarted);
            }
        });

        manager().createOrUpdateEntity(id, "first", MOVED, null);
        firstIsDone.countDown();
        second.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(second.isAlive(), "the second rewrite finished");

        assertTrue(manager().entitiesAwayFromNodes().contains(id), "the entity is away from the nodes that hold it");
        assertEquals(List.of(id), index.kNearestNeighbors(MOVED, 1, 10f));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "latch");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
